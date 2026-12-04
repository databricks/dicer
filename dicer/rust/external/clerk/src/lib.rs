mod clerk;

// Re-export for_test module for use in other test crates.
pub use clerk::{
    check_clerk_invariants_for_test,
    configure_direct_clerk_internal,
    disable_reuse_lookups_internal,
    get_latest_generation_for_test,
    get_next_stub_for_key_internal,
    get_stub_for_key_two_level_internal,
    set_dicer_client_feature_rollout_flag_for_test,
    set_slicelet_port_override_internal,
    set_source_ip_internal,
    set_watch_from_data_plane_internal,
    Clerk,
    ClerkBuilder,
};
