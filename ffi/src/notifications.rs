//! the account's sync events, as a stream the host polls

use std::sync::Arc;

use async_lock::Mutex;
use rmapi::ClientFiles as _;
use rmapi::notifications::{Notification, Notifications};

use crate::client::{CoreClient, Held};
use crate::error::FfiError;
use crate::files::json;

/// what the notification stream gives
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FfiNotification {
    /// a device finished syncing
    Synced {
        /// the event's JSON
        json: String,
    },
    /// the socket opened again after the last one ended, so a sync may have been missed
    Reconnected,
}

/// the account's sync notifications, which hold the client until closed
#[derive(uniffi::Object)]
pub struct FfiNotifications(Mutex<Option<Notifications<Arc<CoreClient>>>>);

impl std::fmt::Debug for FfiNotifications {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("FfiNotifications")
    }
}

impl FfiNotifications {
    /// a stream over `client`
    pub(crate) fn of(client: Held) -> Arc<Self> {
        Arc::new(Self(Mutex::new(Some(client.shared().notifications()))))
    }
}

#[uniffi::export]
impl FfiNotifications {
    /// wait for the next sync, or for the socket to open again after it ended
    ///
    /// # Errors
    /// `FfiError::Account` when the session was refused, the account refused the socket for
    /// good, a frame could not be read, or the stream was closed.
    pub async fn next(&self) -> Result<FfiNotification, FfiError> {
        let mut held = self.0.lock().await;
        let notifications = held
            .as_mut()
            .ok_or_else(crate::client::signed_out::<FfiError>)?;
        Ok(match notifications.next().await? {
            Notification::Synced(event) => FfiNotification::Synced { json: json(&event) },
            Notification::Reconnected => FfiNotification::Reconnected,
        })
    }

    /// close the socket with a closing handshake and let go of the client
    pub async fn hang_up(&self) {
        let taken = self.0.lock().await.take();
        if let Some(mut notifications) = taken {
            notifications.close().await;
        }
    }
}
