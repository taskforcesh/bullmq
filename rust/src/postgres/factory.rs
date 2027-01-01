use std::sync::Arc;

use async_trait::async_trait;

use crate::backend::{Backend, BackendFactory, BackendOptions, SharedBackend};
use crate::error::Error;

use super::backend::PostgresBackend;
use super::options::PostgresOptions;
use super::pool::Hub;

/// Builds [`PostgresBackend`]s, one per queue, that share one connection pool.
///
/// Set it as the `backend` option of the queue, worker, queue events and flow
/// producer options (see [`PostgresBackend::factory`] for the type-erased
/// form):
///
/// ```no_run
/// use bullmq::postgres::{PostgresBackendFactory, PostgresOptions};
///
/// let factory = PostgresBackendFactory::new(PostgresOptions::new(
///     "postgres://user:pass@localhost:5432/app",
/// ));
/// # let _ = factory;
/// ```
///
/// The pool is created lazily, and closed when the last backend built by the
/// factory is closed. A pool supplied in the [`PostgresOptions`] is never
/// closed. The schema is migrated, or checked, by the first operation of each
/// backend.
pub struct PostgresBackendFactory {
    hub: Result<Arc<Hub>, String>,
}

impl PostgresBackendFactory {
    /// A factory for `options`. Invalid options are reported when the first
    /// backend is created.
    pub fn new(options: PostgresOptions) -> Self {
        Self {
            hub: Hub::new(&options).map(Arc::new).map_err(|e| match e {
                Error::InvalidConfig(message) => message,
                other => other.to_string(),
            }),
        }
    }

    /// Builds the concrete backend of the queue `name`.
    pub fn create_backend(
        &self,
        name: &str,
        opts: &BackendOptions,
    ) -> Result<PostgresBackend, Error> {
        match &self.hub {
            Ok(hub) => PostgresBackend::from_hub(name, hub.clone(), opts),
            Err(message) => Err(Error::InvalidConfig(message.clone())),
        }
    }
}

impl std::fmt::Debug for PostgresBackendFactory {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PostgresBackendFactory")
            .field("schema", &self.hub.as_ref().ok().map(|h| h.schema.clone()))
            .finish()
    }
}

#[async_trait]
impl BackendFactory for PostgresBackendFactory {
    async fn create(&self, name: &str, opts: BackendOptions) -> Result<SharedBackend, Error> {
        let backend = self.create_backend(name, &opts)?;
        Ok(Arc::new(backend) as Arc<dyn Backend>)
    }
}
