//! `LISTEN`/`NOTIFY` listeners.
//!
//! A [`Listener`] owns one dedicated connection, opened outside the query pool
//! so a long-lived `LISTEN` never holds a pool slot, and subscribed to one of
//! the shared notification channels. A reader task consumes every
//! notification as soon as it arrives, so the server's notification queue
//! never backs up behind a busy worker, and wakes the waiters of its queue.

use std::time::Duration;

use sqlx::postgres::{PgConnectOptions, PgListener};
use sqlx::PgPool;
use tokio::sync::{watch, Mutex};
use tokio::task::JoinHandle;

use crate::error::Error;

use super::errors::map_sqlx;
use super::pool::{close_pool, listen_pool};

/// Channel on which producers `pg_notify` the queue of every new job.
pub(crate) const JOBS_CHANNEL: &str = "bullmq_jobs";
/// Channel on which producers `pg_notify` the queue of every new event.
pub(crate) const EVENTS_CHANNEL: &str = "bullmq_events";

/// Bounds of the backoff between attempts to re-establish a lost connection.
const RETRY_MIN: Duration = Duration::from_millis(100);
const RETRY_MAX: Duration = Duration::from_secs(5);

struct Running {
    task: JoinHandle<()>,
    pool: PgPool,
}

struct State {
    /// `application_name` of the connection, empty for none.
    name: String,
    running: Option<Running>,
    closed: bool,
}

pub(crate) struct Listener {
    queue: String,
    channel: &'static str,
    connect: PgConnectOptions,
    /// Turns true when the backend the listener belongs to, or the one it is
    /// derived from, is closed: the reader then stops by itself, even when
    /// nobody calls [`close`](Self::close) on this listener.
    closing: watch::Receiver<bool>,
    state: Mutex<State>,
    signal: watch::Sender<u64>,
}

impl Listener {
    /// A listener of `channel` for the notifications of `queue`. It connects
    /// on first use, naming the connection `name` unless empty. The reader
    /// stops once `closing` turns true.
    pub(crate) fn new(
        queue: &str,
        channel: &'static str,
        name: &str,
        connect: PgConnectOptions,
        closing: watch::Receiver<bool>,
    ) -> Self {
        Self {
            queue: queue.to_string(),
            channel,
            connect,
            closing,
            state: Mutex::new(State {
                name: name.to_string(),
                running: None,
                closed: false,
            }),
            signal: watch::channel(0).0,
        }
    }

    /// A receiver that resolves once the next notification for the queue
    /// arrives (or a reconnection, which may have missed some). Waiters take it
    /// before they look at the datastore, so nothing that happens afterwards is
    /// missed.
    pub(crate) fn signalled(&self) -> watch::Receiver<u64> {
        self.signal.subscribe()
    }

    /// Opens the connection and subscribes to the channel, unless that is
    /// already done. The first connection is made synchronously so a failure is
    /// reported to the caller and the subscription is active when it returns.
    pub(crate) async fn ensure(&self) -> Result<(), Error> {
        let mut state = self.state.lock().await;
        if state.closed {
            return Err(Error::ConnectionClosed);
        }
        if state.running.is_some() {
            return Ok(());
        }
        self.start(&mut state).await
    }

    /// Changes the `application_name` of the connection, reconnecting when it
    /// is already open under another name, and opens it otherwise.
    pub(crate) async fn set_name(&self, name: &str) -> Result<(), Error> {
        let mut state = self.state.lock().await;
        if state.closed {
            return Err(Error::ConnectionClosed);
        }
        if state.running.is_some() && state.name == name {
            return Ok(());
        }
        state.name = name.to_string();
        Self::stop(&mut state).await;
        self.start(&mut state).await
    }

    /// Stops the reader and closes the connection for good.
    pub(crate) async fn close(&self) {
        let mut state = self.state.lock().await;
        state.closed = true;
        Self::stop(&mut state).await;
    }

    async fn start(&self, state: &mut State) -> Result<(), Error> {
        let mut options = self.connect.clone();
        if !state.name.is_empty() {
            options = options.application_name(&state.name);
        }
        let pool = listen_pool(options);
        let mut listener = match self.connect_listener(&pool).await {
            Ok(listener) => listener,
            Err(e) => {
                close_pool(&pool).await;
                return Err(e);
            }
        };

        let queue = self.queue.clone();
        let channel = self.channel;
        let signal = self.signal.clone();
        let mut closing = self.closing.clone();
        let reader_pool = pool.clone();
        let task = tokio::spawn(async move {
            let mut backoff = RETRY_MIN;
            loop {
                // The owning backend was closed. A dropped sender means the
                // backend is gone, which ends the reader as well.
                let closed = async {
                    let _ = closing.wait_for(|closed| *closed).await;
                };
                let received = tokio::select! {
                    received = listener.try_recv() => received,
                    () = closed => {
                        close_pool(&reader_pool).await;
                        break;
                    }
                };
                match received {
                    Ok(Some(n)) => {
                        backoff = RETRY_MIN;
                        if n.channel() == channel && n.payload() == queue {
                            signal.send_modify(|v| *v = v.wrapping_add(1));
                        }
                    }
                    // The connection was lost and re-established: waiters
                    // re-check the datastore, since notifications may have been
                    // missed.
                    Ok(None) => {
                        backoff = RETRY_MIN;
                        signal.send_modify(|v| *v = v.wrapping_add(1));
                    }
                    Err(_) => {
                        signal.send_modify(|v| *v = v.wrapping_add(1));
                        tokio::time::sleep(backoff).await;
                        backoff = (backoff * 2).min(RETRY_MAX);
                    }
                }
            }
        });
        state.running = Some(Running { task, pool });
        Ok(())
    }

    async fn connect_listener(&self, pool: &PgPool) -> Result<PgListener, Error> {
        let mut listener = PgListener::connect_with(pool).await.map_err(map_sqlx)?;
        listener.ignore_pool_close_event(true);
        listener.listen(self.channel).await.map_err(map_sqlx)?;
        Ok(listener)
    }

    async fn stop(state: &mut State) {
        if let Some(running) = state.running.take() {
            running.task.abort();
            let _ = running.task.await;
            close_pool(&running.pool).await;
        }
    }
}

impl Drop for Listener {
    fn drop(&mut self) {
        if let Ok(mut state) = self.state.try_lock() {
            if let Some(running) = state.running.take() {
                running.task.abort();
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::sql::cmd;
    use super::*;

    #[test]
    fn channels_match_the_shared_listen_commands() {
        assert!(cmd::LISTEN_JOBS.contains(&format!("LISTEN {JOBS_CHANNEL};")));
        assert!(cmd::LISTEN_EVENTS.contains(&format!("LISTEN {EVENTS_CHANNEL};")));
    }
}
