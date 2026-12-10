//! Unified error type for all API handlers.
//!
//! Each `AppError` variant maps to an HTTP status code with a JSON body.
//! Internal errors (database, anyhow) are logged server-side with full detail
//! but return only a generic "Internal server error" to the client to avoid
//! leaking implementation details.

use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use serde_json::json;

/// Application error type returned by all handlers via `Result<T, AppError>`.
/// Implements `IntoResponse` to convert each variant into the appropriate HTTP
/// status code and JSON error body.
#[derive(Debug, thiserror::Error)]
pub enum AppError {
    #[error("Not found")]
    NotFound,

    #[error("Bad request: {0}")]
    BadRequest(String),

    #[error("Unauthorized: {0}")]
    Unauthorized(String),

    /// The secure-gallery unlock token is missing, expired or invalid (O7).
    /// A 401 like [`AppError::Unauthorized`], but marked with the
    /// [`GALLERY_LOCKED_HEADER`] header and `error_code: "gallery_locked"`:
    /// the client's ACCOUNT session is fine, so it must re-unlock the secure
    /// gallery instead of refreshing its access token. Without the marker both
    /// clients read every expired-gallery 401 as an expired access token and
    /// refreshed once per failing thumbnail.
    #[error("Secure gallery locked: {0}")]
    GalleryLocked(String),

    #[error("Forbidden: {0}")]
    Forbidden(String),

    #[error("Conflict: {0}")]
    Conflict(String),

    #[error("Payload too large")]
    PayloadTooLarge,

    #[error("Too many requests")]
    TooManyRequests,

    #[error("Storage temporarily unavailable")]
    StorageUnavailable,

    #[error("Internal error: {0}")]
    Internal(String),

    #[error(transparent)]
    Sqlx(#[from] sqlx::Error),

    #[error(transparent)]
    Anyhow(#[from] anyhow::Error),
}

/// Convert `AppError` into an Axum HTTP response.
///
/// Internal errors (`Sqlx`, `Anyhow`, `Internal`) are logged with full detail
/// but return a generic 500 response — never expose internal error messages to
/// the client.
/// Response header on every [`AppError::GalleryLocked`] 401.
pub const GALLERY_LOCKED_HEADER: &str = "x-gallery-locked";

impl IntoResponse for AppError {
    fn into_response(self) -> Response {
        if let AppError::GalleryLocked(msg) = &self {
            let body = axum::Json(json!({ "error": msg, "error_code": "gallery_locked" }));
            return (
                StatusCode::UNAUTHORIZED,
                [(GALLERY_LOCKED_HEADER, "1")],
                body,
            )
                .into_response();
        }
        let (status, message) = match &self {
            AppError::NotFound => (StatusCode::NOT_FOUND, self.to_string()),
            AppError::BadRequest(msg) => (StatusCode::BAD_REQUEST, msg.clone()),
            AppError::Unauthorized(msg) | AppError::GalleryLocked(msg) => {
                (StatusCode::UNAUTHORIZED, msg.clone())
            }
            AppError::Forbidden(msg) => (StatusCode::FORBIDDEN, msg.clone()),
            AppError::Conflict(msg) => (StatusCode::CONFLICT, msg.clone()),
            AppError::PayloadTooLarge => {
                (StatusCode::PAYLOAD_TOO_LARGE, "Payload too large".into())
            }
            AppError::TooManyRequests => {
                (StatusCode::TOO_MANY_REQUESTS, "Too many requests".into())
            }
            AppError::StorageUnavailable => {
                tracing::warn!("Storage unavailable — rejecting request with 503");
                (
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Storage temporarily unavailable".into(),
                )
            }
            AppError::Internal(msg) => {
                tracing::error!("Internal error: {}", msg);
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "Internal server error".into(),
                )
            }
            AppError::Sqlx(e) => {
                tracing::error!("Database error: {}", e);
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "Internal server error".into(),
                )
            }
            AppError::Anyhow(e) => {
                tracing::error!("Internal error: {}", e);
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "Internal server error".into(),
                )
            }
        };

        let body = axum::Json(json!({ "error": message }));
        (status, body).into_response()
    }
}

/// Allow `axum::response::Response` to convert into `AppError` so rate limiters
/// can return a pre-built 429 response through the `?` operator.
impl From<Response> for AppError {
    fn from(_response: Response) -> Self {
        AppError::TooManyRequests
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gallery_locked_is_a_marked_401() {
        let r = AppError::GalleryLocked("expired".into()).into_response();
        assert_eq!(r.status(), StatusCode::UNAUTHORIZED);
        assert_eq!(
            r.headers().get(GALLERY_LOCKED_HEADER).map(|v| v.as_bytes()),
            Some(&b"1"[..])
        );
    }

    #[test]
    fn a_plain_401_carries_no_gallery_marker() {
        // Clients refresh the access token on an unmarked 401 — the marker must
        // stay specific to the gallery gate.
        let r = AppError::Unauthorized("bad session".into()).into_response();
        assert_eq!(r.status(), StatusCode::UNAUTHORIZED);
        assert!(r.headers().get(GALLERY_LOCKED_HEADER).is_none());
    }
}
