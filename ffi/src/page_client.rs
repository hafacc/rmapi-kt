//! the client's calls that read and write a document's pages

use std::sync::Arc;

use rmapi::files::page::Page;
use rmapi::{ClientFiles as _, ClientPage, ItemId, PageId, TypedRef};

use crate::client::FfiClient;
use crate::error::{FfiAllPagesError, FfiOpenPageError, FfiPageError, FfiPutPageError};
use crate::files::FfiDeviceModel;
use crate::held::Shared;
use crate::ids::FfiRef;
use crate::page::{FfiPage, PageHolder};

/// a page a client holds, with the document and page it is
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiClientPage {
    /// the page
    pub page: Arc<FfiPage>,
    /// the id of the document it is of
    pub document: ItemId,
    /// its id
    pub id: PageId,
}

impl From<ClientPage<Shared>> for FfiClientPage {
    fn from(page: ClientPage<Shared>) -> Self {
        Self {
            document: page.item().id(),
            id: page.id(),
            page: FfiPage::holding(PageHolder::Client(Box::new(page))),
        }
    }
}

/// a page to write with the others of a document
#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiPagePut {
    /// the page's id
    pub id: PageId,
    /// the page
    pub page: Arc<FfiPage>,
}

/// a copy of `page` to write, or the failure of a page already released
fn copy_of(page: &FfiPage) -> Result<Page, FfiPutPageError> {
    page.copy().map_err(|error| {
        FfiPutPageError::from(rmapi::Error::Transport(
            crate::platform::TransportError::Failed {
                reason: error.to_string(),
            },
        ))
    })
}

/// a document's new reference, as the host reads it
fn written(item: rmapi::DocumentRef) -> FfiRef {
    FfiRef::typed(TypedRef::Document(item))
}

#[uniffi::export]
impl FfiClient {
    /// a page of the document, held by the client, or `None` if it was never drawn on
    ///
    /// # Errors
    /// `FfiOpenPageError` if the page cannot be read or the client holds it already.
    pub async fn page(
        &self,
        document: FfiRef,
        page: PageId,
    ) -> Result<Option<FfiClientPage>, FfiOpenPageError> {
        let item = document.document()?;
        let client = self.client::<FfiOpenPageError>()?;
        Ok(client.shared().page(item, page).await?.map(Into::into))
    }

    /// the account's copy of a page, not held, or `None` if it was never drawn on
    ///
    /// # Errors
    /// `FfiPageError` if the page cannot be read.
    pub async fn account_page(
        &self,
        document: FfiRef,
        page: PageId,
    ) -> Result<Option<Arc<FfiPage>>, FfiPageError> {
        let item = document.document()?;
        let client = self.client::<FfiPageError>()?;
        Ok(client
            .account_page(item, page)
            .await?
            .map(|read| FfiPage::holding(PageHolder::Plain(read))))
    }

    /// every page of the document that was drawn on, each held by the client
    ///
    /// # Errors
    /// `FfiAllPagesError` if the pages cannot be read or the client holds one already.
    pub async fn all_pages(
        &self,
        document: FfiRef,
    ) -> Result<Vec<FfiClientPage>, FfiAllPagesError> {
        let item = document.document()?;
        let client = self.client::<FfiAllPagesError>()?;
        Ok(client
            .shared()
            .all_pages(item)
            .await?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    /// write a copy of `value` as page `page`, returning the document's new reference
    ///
    /// # Errors
    /// `FfiPutPageError` if the document changed since `document` was read, or the write
    /// failed.
    pub async fn put_page(
        &self,
        document: FfiRef,
        page: PageId,
        value: Arc<FfiPage>,
    ) -> Result<FfiRef, FfiPutPageError> {
        let item = document.document()?;
        let copy = copy_of(&value)?;
        let client = self.client::<FfiPutPageError>()?;
        Ok(written(client.put_page(item, page, &copy).await?))
    }

    /// write a copy of each of `pages` in one root write, returning the document's new
    /// reference
    ///
    /// # Errors
    /// As for `put_page`.
    pub async fn put_many_pages(
        &self,
        document: FfiRef,
        pages: Vec<FfiPagePut>,
    ) -> Result<FfiRef, FfiPutPageError> {
        let item = document.document()?;
        let copies = pages
            .iter()
            .map(|put| Ok((put.id, copy_of(&put.page)?)))
            .collect::<Result<Vec<(PageId, Page)>, FfiPutPageError>>()?;
        let client = self.client::<FfiPutPageError>()?;
        Ok(written(client.put_many_pages(item, &copies).await?))
    }

    /// hold a copy of `value` as page `page` of the document
    ///
    /// # Errors
    /// `FfiOpenPageError::AlreadyOpen` if the client holds the page already.
    pub fn adopt(
        &self,
        document: FfiRef,
        page: PageId,
        value: Arc<FfiPage>,
    ) -> Result<FfiClientPage, FfiOpenPageError> {
        let item = document.document()?;
        let copy = value.copy().map_err(|error| {
            FfiOpenPageError::from(rmapi::Error::Transport(
                crate::platform::TransportError::Failed {
                    reason: error.to_string(),
                },
            ))
        })?;
        let client = self.client::<FfiOpenPageError>()?;
        Ok(client
            .shared()
            .adopt(item, page, copy)
            .map_err(|refused| FfiOpenPageError::AlreadyOpen {
                description: refused.to_string(),
                id: refused.open.id,
                page: refused.open.page,
            })?
            .into())
    }

    /// a blank page as tablet `model` makes it, held as page `page` of the document
    ///
    /// # Errors
    /// `FfiOpenPageError::AlreadyOpen` if the client holds the page already.
    pub fn blank_page(
        &self,
        document: FfiRef,
        page: PageId,
        model: FfiDeviceModel,
    ) -> Result<FfiClientPage, FfiOpenPageError> {
        let item = document.document()?;
        let client = self.client::<FfiOpenPageError>()?;
        Ok(client
            .shared()
            .blank_page(item, page, model.into())
            .map_err(|open| FfiOpenPageError::AlreadyOpen {
                description: open.to_string(),
                id: open.id,
                page: open.page,
            })?
            .into())
    }
}
