//! Shared albums — multi-user photo sharing.
//!
//! Album owners can add members (other users on this server). Members can
//! view and download every photo in the album and add their own; only the
//! album owner or whoever added a photo can remove it. Who may fetch a photo's
//! media is decided in [`access`].
//!
//! Handlers have moved to [`crate::gallery::shared`].

pub mod access;
pub mod models;
