use std::fmt;

/// Strongly typed domain errors mapped cleanly across internal APIs and JNI.
#[derive(Debug)]
pub enum CoreError {
    Validation(String),
    NotFound(String),
    Conflict {
        message: String,
        current_updated_at: Option<i64>,
    },
    Upstream(String),
    Cancelled,
    Db(String),
    Io(String),
    Internal(String),
}

impl CoreError {
    pub fn status_code(&self) -> u16 {
        match self {
            Self::Validation(_) => 400,
            Self::NotFound(_) => 404,
            Self::Conflict { .. } => 409,
            Self::Upstream(_) => 502,
            Self::Cancelled => 499,
            Self::Db(_) | Self::Io(_) | Self::Internal(_) => 500,
        }
    }
}

impl fmt::Display for CoreError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Validation(msg)
            | Self::NotFound(msg)
            | Self::Upstream(msg)
            | Self::Db(msg)
            | Self::Io(msg)
            | Self::Internal(msg) => f.write_str(msg),
            Self::Conflict { message, .. } => f.write_str(message),
            Self::Cancelled => f.write_str("Cancelled"),
        }
    }
}

impl std::error::Error for CoreError {}

impl From<rusqlite::Error> for CoreError {
    fn from(err: rusqlite::Error) -> Self {
        Self::Db(err.to_string())
    }
}

impl From<serde_json::Error> for CoreError {
    fn from(err: serde_json::Error) -> Self {
        Self::Validation(format!("Invalid JSON: {err}"))
    }
}

impl From<std::io::Error> for CoreError {
    fn from(err: std::io::Error) -> Self {
        Self::Io(err.to_string())
    }
}

pub type Result<T> = std::result::Result<T, CoreError>;
