//! Prints the Dicer Assigner port flag, so tests can observe how a process started with a given
//! environment resolves it. If given a port argument, first overrides the flag with that port.
//! Panics, exiting nonzero, when `DB_CONF` is malformed or the override cannot be set.

use common_conf_rust_static_flag::static_flag;
use common_conf_rust_static_flag_test::override_static_flag_value;

static_flag!(
    DICER_ASSIGNER_RPC_PORT,
    "databricks.dicer.assigner.rpc.port",
    u16,
    24500,
    "The port used to talk to the Dicer Assigner"
);

fn main() {
    let override_port_opt: Option<u16> = std::env::args()
        .nth(1)
        .map(|arg: String| arg.parse().expect("the argument should be a port"));
    if let Some(override_port) = override_port_opt {
        override_static_flag_value(DICER_ASSIGNER_RPC_PORT.name(), override_port)
            .expect("override should be set");
    }
    println!("{}", DICER_ASSIGNER_RPC_PORT.get());
}
