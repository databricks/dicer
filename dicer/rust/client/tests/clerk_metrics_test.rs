use dicer_rust_client::{ClerkFactoryContext, ClerkMetrics, ResourceType};
use dicer_rust_external_types::target::{new_app_target, new_kubernetes_target};
use dicer_rust_external_types::Target;
use raf_metrics_testing::{verify_encoded_counter, verify_encoded_histogram};

/// Verifies the value of the `dicer_clerk_getstubforkey_call_count_total` counter for the given
/// target, factory context, and secondary-key-ness.
fn verify_get_stub_for_key_call_count(
    target: &Target,
    target_cluster: &str,
    target_instance_id: &str,
    factory_context: ClerkFactoryContext,
    secondary_key_provided: bool,
    expected: u64,
) {
    verify_encoded_counter(
        "dicer_clerk_getstubforkey_call_count_total",
        "The number of times Clerk was called to get a stub for a key",
        &[
            ("targetCluster", target_cluster),
            ("targetName", target.name()),
            ("targetInstanceId", target_instance_id),
            ("factoryContext", factory_context),
            ("secondaryKeyProvided", &secondary_key_provided.to_string()),
        ],
        expected,
    );
}

/// Verifies the value of the `dicer_clerk_created_total` counter for the given target and
/// factory context.
fn verify_clerk_created_total(
    target: &Target,
    target_cluster: &str,
    target_instance_id: &str,
    factory_context: ClerkFactoryContext,
    expected: u64,
) {
    verify_encoded_counter(
        "dicer_clerk_created_total",
        "The number of Clerk instances created in this process. Incremented once per Clerk \
         construction, labeled by the target and the entry point used to create the Clerk.",
        &[
            ("targetCluster", target_cluster),
            ("targetName", target.name()),
            ("targetInstanceId", target_instance_id),
            ("factoryContext", factory_context),
        ],
        expected,
    );
}

/// Verifies that [`ClerkMetrics::increment_clerk_created_count`] increments
/// `dicer_clerk_created_total` for the (target, factory context) labels.
fn verify_increment_clerk_created_count(
    target: &Target,
    target_cluster: &str,
    target_instance_id: &str,
) {
    let factory_context: ClerkFactoryContext = "clerk";

    // Setup: Create a ClerkMetrics and verify the initial creation counter is 0.
    let clerk_metrics = ClerkMetrics::new(target, factory_context);
    verify_clerk_created_total(target, target_cluster, target_instance_id, factory_context, 0);

    // Setup: Record one Clerk creation.
    clerk_metrics.increment_clerk_created_count();

    // Verify: The Clerk creation counter is now 1.
    verify_clerk_created_total(target, target_cluster, target_instance_id, factory_context, 1);
}

/// Verifies that [`ClerkMetrics::increment_get_stub_for_key_call_count_without_secondary_key`] and
/// [`ClerkMetrics::increment_get_stub_for_key_call_count_with_secondary_key`] increment
/// `dicer_clerk_getstubforkey_call_count_total` for the (target, factory context, secondary key
/// provided) labels.
fn verify_increment_get_stub_for_key_call_count(
    target: &Target,
    target_cluster: &str,
    target_instance_id: &str,
) {
    let factory_context: ClerkFactoryContext = "clerk";

    // Setup: Create a ClerkMetrics and verify the initial getStubForKey counter is 0.
    let clerk_metrics = ClerkMetrics::new(target, factory_context);
    verify_get_stub_for_key_call_count(
        target,
        target_cluster,
        target_instance_id,
        factory_context,
        false,
        0,
    );

    // Setup: Increment the counter once and then nine more times.
    clerk_metrics.increment_get_stub_for_key_call_count_without_secondary_key();
    verify_get_stub_for_key_call_count(
        target,
        target_cluster,
        target_instance_id,
        factory_context,
        false,
        1,
    );
    for _ in 0..9 {
        clerk_metrics.increment_get_stub_for_key_call_count_without_secondary_key();
    }

    // Verify: The counter accumulated correctly.
    verify_get_stub_for_key_call_count(
        target,
        target_cluster,
        target_instance_id,
        factory_context,
        false,
        10,
    );

    // Setup: Increment the counter multiple times with a secondary key.
    clerk_metrics.increment_get_stub_for_key_call_count_with_secondary_key();
    verify_get_stub_for_key_call_count(
        target,
        target_cluster,
        target_instance_id,
        factory_context,
        true,
        1,
    );
    for _ in 0..9 {
        clerk_metrics.increment_get_stub_for_key_call_count_with_secondary_key();
    }

    // Verify: The counter accumulated correctly, without affecting the single-key counter, which
    // stays at 10 from the previous increments.
    verify_get_stub_for_key_call_count(
        target,
        target_cluster,
        target_instance_id,
        factory_context,
        true,
        10,
    );
    verify_get_stub_for_key_call_count(
        target,
        target_cluster,
        target_instance_id,
        factory_context,
        false,
        10,
    );
}

/// Verifies the get_next_stub_for_key call-count metric's labels and independent counts per
/// returned resource type for the given target.
fn verify_increment_get_next_stub_for_key_call_count(
    target: &Target,
    target_cluster: &str,
    target_instance_id: &str,
) {
    let factory_context: ClerkFactoryContext = "clerk";
    let metrics = ClerkMetrics::new(target, factory_context);
    let resource_types = [
        (ResourceType::AssignedResource, "assigned"),
        (ResourceType::FallbackResource, "fallback"),
        (ResourceType::RandomAssignedResource, "randomAssigned"),
    ];
    for (resource_index, &(resource_type, label)) in resource_types.iter().enumerate() {
        // Verify: Initial values are 0 for every resource type.
        verify_encoded_counter(
            "dicer_clerk_getnextstubforkey_call_count_total",
            "The number of getNextStubForKey calls",
            &[
                ("targetCluster", target_cluster),
                ("targetName", target.name()),
                ("targetInstanceId", target_instance_id),
                ("factoryContext", factory_context),
                ("resourceType", label),
            ],
            0,
        );
        // Setup: Record a distinct number of calls per resource type.
        for _ in 0..resource_index + 1 {
            metrics.increment_get_next_stub_for_key_call_count(resource_type);
        }
    }

    // Verify: Each resource type's counter reflects exactly its own calls.
    for (resource_index, &(_, label)) in resource_types.iter().enumerate() {
        verify_encoded_counter(
            "dicer_clerk_getnextstubforkey_call_count_total",
            "The number of getNextStubForKey calls",
            &[
                ("targetCluster", target_cluster),
                ("targetName", target.name()),
                ("targetInstanceId", target_instance_id),
                ("factoryContext", factory_context),
                ("resourceType", label),
            ],
            (resource_index + 1) as u64,
        );
    }
}

/// Verifies the get_next_stub_for_key picked-resource-count histogram's labels, sum, count, and
/// buckets for the given target. Observations above 10 go in the infinite bucket.
fn verify_observe_get_next_stub_for_key_picked_resource_count(
    target: &Target,
    target_cluster: &str,
    target_instance_id: &str,
) {
    let factory_context: ClerkFactoryContext = "clerk";
    let metrics = ClerkMetrics::new(target, factory_context);
    let samples: [usize; 4] = [1, 5, 15, 32];

    // Setup: Observe several samples.
    for sample in samples {
        metrics.observe_get_next_stub_for_key_picked_resource_count(sample);
    }

    // Verify: The histogram recorded one observation per call, summing to the observed total.
    // Check the labels and all buckets.
    let buckets: Vec<(f64, u64)> = [1.0, 2.0, 4.0, 6.0, 8.0, 10.0, f64::INFINITY]
        .into_iter()
        .map(|bound| {
            (
                bound,
                samples
                    .iter()
                    .filter(|&&sample| sample as f64 <= bound)
                    .count() as u64,
            )
        })
        .collect();
    verify_encoded_histogram(
        "dicer_clerk_getnextstubforkey_picked_resource_count_histogram",
        "The number of resources picked so far at a getNextStubForKey call",
        &[
            ("targetCluster", target_cluster),
            ("targetName", target.name()),
            ("targetInstanceId", target_instance_id),
            ("factoryContext", factory_context),
        ],
        samples.iter().sum::<usize>() as f64,
        samples.len() as u64,
        &buckets,
    );
}

#[test]
fn test_increment_clerk_created_count_kubernetes_target() {
    // Test plan: Verify that increment_clerk_created_count increments dicer_clerk_created_total
    // exactly once for a Kubernetes target.
    let target = new_kubernetes_target(
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "clerk-created-test-k8s",
    )
    .expect("Failed to create target");
    verify_increment_clerk_created_count(
        &target,
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "",
    );
}

#[test]
fn test_increment_clerk_created_count_app_target() {
    // Test plan: Verify that increment_clerk_created_count increments dicer_clerk_created_total
    // exactly once for an App target.
    let target = new_app_target("clerk-created-test-app", "instance-id").unwrap();
    verify_increment_clerk_created_count(&target, "", "instance-id");
}

#[test]
fn test_increment_get_stub_for_key_call_count_kubernetes_target() {
    // Test plan: Verify that increment_get_stub_for_key_call_count increments the corresponding
    // counter for a Kubernetes target. First verify the initial value is 0, then increment the
    // counter multiple times and verify the accumulated value.
    let target = new_kubernetes_target(
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "clerk-getstubforkey-test-k8s",
    )
    .expect("Failed to create target");
    verify_increment_get_stub_for_key_call_count(
        &target,
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "",
    );
}

#[test]
fn test_increment_get_stub_for_key_call_count_app_target() {
    // Test plan: Verify that increment_get_stub_for_key_call_count increments the corresponding
    // counter for an App target. First verify the initial value is 0, then increment the counter
    // multiple times and verify the accumulated value.
    let target = new_app_target("clerk-getstubforkey-test-app", "instance-id").unwrap();
    verify_increment_get_stub_for_key_call_count(&target, "", "instance-id");
}

#[test]
fn test_increment_get_next_stub_for_key_call_count_kubernetes_target() {
    // Test plan: Verify that increment_get_next_stub_for_key_call_count increments the
    // corresponding label for the dicer_clerk_getnextstubforkey_call_count_total metric. Verify by
    // calling it with each resource type a distinct number of times and assert that each resource
    // type's counter reflects exactly the number of calls made. Check labels for a Kubernetes
    // target.
    let target = new_kubernetes_target(
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "clerk-getnextstubforkey-test-k8s",
    )
    .unwrap();
    verify_increment_get_next_stub_for_key_call_count(
        &target,
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "",
    );
}

#[test]
fn test_increment_get_next_stub_for_key_call_count_app_target() {
    // Test plan: Verify that increment_get_next_stub_for_key_call_count increments the
    // corresponding label for the dicer_clerk_getnextstubforkey_call_count_total metric. Verify by
    // calling it with each resource type a distinct number of times and assert that each resource
    // type's counter reflects exactly the number of calls made. Check labels for an App target,
    // including its instance ID.
    let target = new_app_target("clerk-getnextstubforkey-test-app", "instance-id").unwrap();
    verify_increment_get_next_stub_for_key_call_count(&target, "", "instance-id");
}

#[test]
fn test_observe_get_next_stub_for_key_picked_resource_count_kubernetes_target() {
    // Test plan: Verify that observe_get_next_stub_for_key_picked_resource_count records each call
    // into the histogram. Verify by calling with different values and assert that the total sum
    // matches the sum of all observations. Also verify exact labels and all buckets for a
    // Kubernetes target, including values above the largest finite bucket.
    let target = new_kubernetes_target(
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "clerk-picked-resource-count-test-k8s",
    )
    .unwrap();
    verify_observe_get_next_stub_for_key_picked_resource_count(
        &target,
        "kubernetes-cluster:test-env/cloud1/public/region1/clustertype2/01",
        "",
    );
}

#[test]
fn test_observe_get_next_stub_for_key_picked_resource_count_app_target() {
    // Test plan: Verify that observe_get_next_stub_for_key_picked_resource_count records each call
    // into the histogram. Verify by calling with different values and assert that the total sum
    // matches the sum of all observations. Also verify exact labels and all buckets for an App
    // target, including its instance ID.
    let target = new_app_target("clerk-picked-resource-count-test-app", "instance-id").unwrap();
    verify_observe_get_next_stub_for_key_picked_resource_count(&target, "", "instance-id");
}
