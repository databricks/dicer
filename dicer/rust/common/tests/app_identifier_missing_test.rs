use dicer_rust_common::DicerAppIdentifier;

#[test]
fn test_get_from_env_without_app_metadata() {
    // Test plan: Verify that the process has no `DicerAppIdentifier`. Verify this by checking that
    // calling `get_from_env` returns `Ok(None)`.
    assert_eq!(
        DicerAppIdentifier::get_from_env().expect("Expected no error without app metadata"),
        None
    );
}
