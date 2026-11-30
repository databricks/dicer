use dicer_rust_external_types::target::get_instance_id;
use dicer_rust_friend_external::new_app_target;

#[test]
fn test_create_returns_app_target() {
    // Test plan: Verify that the `new_app_target` method returns AppTargets that are distinguishable
    // from other AppTargets with different instanceIds.
    let target1 = new_app_target("name", "instance-id1").expect("Should create valid AppTarget");
    let target2 = new_app_target("name", "instance-id2").expect("Should create valid AppTarget");

    assert_ne!(target1, target2);
    assert_eq!(get_instance_id(&target1), Some("instance-id1"));
    assert_eq!(get_instance_id(&target2), Some("instance-id2"));
}

#[test]
fn test_create_rejects_invalid_rfc_1123_labels() {
    // Test plan: Verify that `new_app_target` validates both arguments.
    // Verify: an app name with an uppercase character and an app instance ID ending in '-' are
    // both rejected.
    new_app_target("Name", "instance-id").unwrap_err();
    new_app_target("name", "instance-id-").unwrap_err();
}
