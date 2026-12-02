//! Identifies the app instance that the current process belongs to.

use std::fmt::{self, Display, Formatter};

/// An identifier for an instance of an app. This identifier uniquely identifies the instance of
/// the app across the app's known universe of deployment environments.
///
/// The only way to obtain a [`DicerAppIdentifier`] is through
/// [`DicerAppIdentifier::get_from_env`], so a holder of an identifier knows that it was constructed
/// with verified values.
#[derive(Clone, Debug, Eq, Hash, PartialEq)]
pub struct DicerAppIdentifier {
    /// The name of the app.
    name: String,
    /// The identifier of the running instance of the app.
    instance_id: String,
}

impl DicerAppIdentifier {
    /// Returns the [`DicerAppIdentifier`] of the current process. This always returns `Ok(None)`.
    pub fn get_from_env() -> anyhow::Result<Option<DicerAppIdentifier>> {
        Ok(None)
    }

    /// Returns the name of the app.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// Returns the identifier of the running instance of the app.
    pub fn instance_id(&self) -> &str {
        &self.instance_id
    }
}

impl Display for DicerAppIdentifier {
    fn fmt(&self, f: &mut Formatter<'_>) -> fmt::Result {
        write!(f, "DicerAppIdentifier(name={}, instanceId={})", self.name, self.instance_id)
    }
}
