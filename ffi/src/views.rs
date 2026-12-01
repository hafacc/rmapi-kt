//! the buffers of `rmapi::views`, each read by the Kotlin view class of the same name

use crate::bytes::Payload;

/// declare a buffer type over the payload it crosses as
macro_rules! view {
    ($(#[$doc:meta])* $name:ident) => {
        $(#[$doc])*
        #[derive(Debug, Clone, PartialEq, Eq)]
        pub struct $name(pub(crate) Vec<u8>);

        uniffi::custom_type!($name, Payload, {
            lower: |view| Payload::from(view.0),
            try_lift: |payload| Ok($name(payload.into_bytes()?.into())),
        });
    };
}

view!(
    /// every item of the offline library and their version, buffer kind 3
    LibraryItems
);
view!(
    /// the changed items, removed ids and new version of the offline library, buffer kind 3
    LibraryChanges
);
view!(
    /// the account's items with the `.metadata` and `.content` that were read, buffer kind 4
    ItemListing
);
view!(
    /// what a page shows differently since a version, buffer kind 1
    PageChanges
);
view!(
    /// what a template draws on a page, buffer kind 5
    TemplateMarks
);
