//! bytes that cross the boundary in one copy, by address from [`PARKED_FROM`] up

use crate::platform::TransportError;
use std::fmt::{self, Debug, Formatter};
use std::sync::Arc;

/// the number of bytes from which crossing by address is cheaper
pub(crate) const PARKED_FROM: usize = 8 * 1024;

/// how many times its length a buffer's capacity may be and still be parked whole
const PARKED_SLACK: usize = 2;

/// the number of bytes from which the core parks bytes for the platform to copy
#[uniffi::export]
#[must_use]
pub const fn parked_from() -> u64 {
    PARKED_FROM as u64
}

/// bytes kept on this side of the boundary until the platform has copied them, which nothing
/// else in the core reads, since the platform may read them in place and write to them
#[derive(uniffi::Object)]
pub struct HeldBytes {
    bytes: Vec<u8>,
}

impl Debug for HeldBytes {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        formatter
            .debug_tuple("HeldBytes")
            .field(&self.bytes.len())
            .finish()
    }
}

/// bytes the platform holds, for the core to copy into its own memory
#[uniffi::export(foreign)]
pub trait LentBytes: Send + Sync {
    /// copy the bytes to `address`
    ///
    /// # Errors
    /// Whatever the platform throws.
    fn copy_to(&self, address: u64) -> Result<(), TransportError>;
}

/// bytes on their way across
#[derive(uniffi::Enum)]
pub enum Payload {
    /// bytes that cross with the call
    Inline {
        /// the bytes
        bytes: Vec<u8>,
    },
    /// the core's bytes, left in place for the platform to copy
    Parked {
        /// the holder of the bytes, destroyed once they are copied
        held: Arc<HeldBytes>,
        /// the address of the first byte
        address: u64,
        /// the number of bytes
        size: u64,
    },
    /// the platform's bytes, which it copies into the core's memory
    Lent {
        /// the copier
        lent: Arc<dyn LentBytes>,
        /// the number of bytes
        size: u64,
    },
}

impl Debug for Payload {
    fn fmt(&self, formatter: &mut Formatter<'_>) -> fmt::Result {
        let (name, size) = match self {
            Self::Inline { bytes } => ("Inline", bytes.len() as u64),
            Self::Parked { size, .. } => ("Parked", *size),
            Self::Lent { size, .. } => ("Lent", *size),
        };
        formatter.debug_tuple(name).field(&size).finish()
    }
}

impl From<rmapi::Bytes> for Payload {
    fn from(bytes: rmapi::Bytes) -> Self {
        if bytes.len() < PARKED_FROM {
            Self::Inline {
                bytes: bytes.into(),
            }
        } else {
            // the core's buffer when it holds it alone, and otherwise a copy, so the platform's
            // bytes are its alone; a mostly empty buffer is copied rather than kept whole
            let mut bytes = Vec::from(bytes);
            if bytes.capacity() / PARKED_SLACK > bytes.len() {
                bytes = bytes.as_slice().to_vec();
            }
            Self::Parked {
                address: u64::try_from(bytes.as_ptr().expose_provenance()).unwrap_or_default(),
                size: bytes.len() as u64,
                held: Arc::new(HeldBytes { bytes }),
            }
        }
    }
}

impl From<Vec<u8>> for Payload {
    fn from(bytes: Vec<u8>) -> Self {
        if bytes.len() < PARKED_FROM {
            Self::Inline { bytes }
        } else {
            Self::from(rmapi::Bytes::from(bytes))
        }
    }
}

impl Payload {
    /// the bytes of a payload the platform handed over
    pub(crate) fn into_bytes(self) -> uniffi::Result<rmapi::Bytes> {
        match self {
            Self::Inline { bytes } => Ok(bytes.into()),
            // the platform may be reading or writing them in place, and handing out the core's
            // own bytes back to it is not something either platform does
            Self::Parked { .. } => Err(TransportError::Failed {
                reason: "the core's own bytes came back to it".to_owned(),
            }
            .into()),
            Self::Lent { lent, size } => {
                // zeroed first: setting the length after the copy needs unsafe code
                let mut bytes = vec![0; usize::try_from(size)?];
                lent.copy_to(u64::try_from(bytes.as_mut_ptr().expose_provenance())?)?;
                Ok(bytes.into())
            }
        }
    }
}

/// bytes that are a byte array to the platform and a [`Payload`] on the way
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Bytes(pub(crate) rmapi::Bytes);

impl Bytes {
    pub(crate) fn of(bytes: impl Into<rmapi::Bytes>) -> Self {
        Self(bytes.into())
    }
}

uniffi::custom_type!(Bytes, Payload, {
    lower: |bytes| Payload::from(bytes.0),
    try_lift: |payload| Ok(Bytes(payload.into_bytes()?)),
});

#[cfg(test)]
mod tests {
    use super::{Bytes, LentBytes, PARKED_FROM, Payload};
    use crate::platform::TransportError;
    use std::sync::{Arc, Mutex};
    use uniffi::{Lift, Lower};

    #[test]
    fn few_bytes_cross_with_the_answer_and_many_stay_where_they_are() {
        let few = vec![7; PARKED_FROM - 1];
        assert!(matches!(Payload::from(few.clone()), Payload::Inline { bytes } if bytes == few));
        let many = vec![9; PARKED_FROM];
        let parked = Payload::from(many.clone());
        let Payload::Parked {
            held,
            address,
            size,
        } = &parked
        else {
            panic!("many bytes are parked");
        };
        assert!(*address != 0);
        assert_eq!(*size, many.len() as u64);
        assert_eq!(held.bytes, many);
        assert_eq!(format!("{held:?}"), format!("HeldBytes({PARKED_FROM})"));
        assert!(
            parked.into_bytes().is_err(),
            "parked bytes are not taken back"
        );
    }

    #[test]
    fn mostly_empty_buffers_are_copied_to_fit() {
        let mut roomy = Vec::with_capacity(PARKED_FROM * 4);
        roomy.resize(PARKED_FROM, 3);
        let start = roomy.as_ptr().addr() as u64;
        let Payload::Parked { held, address, .. } = Payload::from(roomy) else {
            panic!("many bytes are parked");
        };
        assert_ne!(address, start, "a mostly empty buffer is copied");
        assert_eq!(held.bytes.capacity(), PARKED_FROM);
        assert_eq!(held.bytes, vec![3; PARKED_FROM]);
    }

    #[test]
    fn bytes_are_parked_where_only_the_platform_reads_them() {
        let alone = rmapi::Bytes::from(vec![5; PARKED_FROM]);
        let start = alone.as_ptr().addr() as u64;
        let Payload::Parked { address, .. } = Payload::from(alone) else {
            panic!("many bytes are parked");
        };
        assert_eq!(
            address, start,
            "bytes the core holds alone are parked in place"
        );
        let shared = rmapi::Bytes::from(vec![6; PARKED_FROM]);
        let Payload::Parked { address, .. } = Payload::from(shared.clone()) else {
            panic!("many bytes are parked");
        };
        assert_ne!(
            address,
            shared.as_ptr().addr() as u64,
            "shared bytes are copied"
        );
    }

    /// a platform that is asked to copy its bytes, and says where to or refuses
    struct Asked {
        refuse: bool,
        address: Mutex<Option<u64>>,
    }

    impl LentBytes for Asked {
        fn copy_to(&self, address: u64) -> Result<(), TransportError> {
            *self.address.lock().unwrap() = Some(address);
            if self.refuse {
                Err(TransportError::Failed {
                    reason: "refused".to_owned(),
                })
            } else {
                Ok(())
            }
        }
    }

    #[test]
    fn bytes_lent_are_copied_into_memory_made_for_them() {
        let asked = Arc::new(Asked {
            refuse: false,
            address: Mutex::new(None),
        });
        let lent = Payload::Lent {
            lent: Arc::<Asked>::clone(&asked),
            size: 3,
        };
        let bytes = lent.into_bytes().unwrap();
        assert_eq!(bytes, vec![0, 0, 0]);
        assert_eq!(
            *asked.address.lock().unwrap(),
            Some(bytes.as_ptr().addr() as u64)
        );
        let refused = Payload::Lent {
            lent: Arc::new(Asked {
                refuse: true,
                address: Mutex::new(None),
            }),
            size: 3,
        };
        assert!(refused.into_bytes().is_err());
    }

    #[test]
    fn bytes_that_came_with_the_call_are_lifted_as_they_are() {
        let inline = Payload::Inline { bytes: vec![1, 2] };
        let lifted = <Bytes as Lift<crate::UniFfiTag>>::try_lift(<Payload as Lower<
            crate::UniFfiTag,
        >>::lower(inline))
        .unwrap();
        assert_eq!(lifted, Bytes::of(vec![1, 2]));
    }
}
