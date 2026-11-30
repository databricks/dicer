//! Ports that Dicer clients use. Counterpart of `dicer/client/src/Ports.scala`.

/// The TCP port on which Slicelets listen for assignment watch RPCs in production.
///
/// It is the default of the `databricks.dicer.slicelet.rpc.port` flag, which the Clerk reads to
/// reach Slicelets and the Slicelet reads to serve. Tests override that flag to listen on any port.
pub(crate) const SLICELET_ASSIGNMENT_SERVER_PORT: u16 = 24510;
