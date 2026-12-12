use prometheus_client::encoding::EncodeLabelSet;
use prometheus_client::metrics::counter::Counter;
use prometheus_client::metrics::histogram::Histogram;
use dicer_rust_common::TargetMetricLabels;
use dicer_rust_external_types::Target;
use raf_metrics::{counter, histogram};

/// Identifies the factory that created a Clerk. Surfaces as a low-cardinality label on Clerk
/// metrics so that Clerk usage can be attributed to its factory.
///
/// Keep the set of values small and lowerCamelCase to bound the cardinality of the
/// corresponding metric label.
pub type ClerkFactoryContext = &'static str;

/// The type of resource a `ClerkImpl::get_next_stub_for_key` call returned, surfaced as the
/// resourceType label on the get_next_stub_for_key metric.
#[derive(Clone, Copy, Debug)]
pub enum ResourceType {
    /// A pick of an assigned resource.
    AssignedResource,
    /// A pick of the fallback resource.
    FallbackResource,
    /// A random pick of an assigned resource made after all resources are exhausted.
    RandomAssignedResource,
}

impl ResourceType {
    /// The label value for the get_next_stub_for_key metric.
    fn label(self) -> &'static str {
        match self {
            Self::AssignedResource => "assigned",
            Self::FallbackResource => "fallback",
            Self::RandomAssignedResource => "randomAssigned",
        }
    }
}

/// Prometheus labels for Clerk metrics, broken down by target and the Clerk's factory context.
///
/// The label values are camel case to keep parity with the Scala counterpart in
/// `dicer/client/src/ClerkMetrics.scala`.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
struct ClerkMetricLabels {
    /// The cluster URI of the target, or empty if the target names no cluster.
    targetCluster: String,
    /// The name of the target.
    targetName: String,
    /// The instance ID of the target, or empty if the target has none.
    targetInstanceId: String,
    /// The factory context of the Clerk that recorded the metric.
    factoryContext: String,
}

impl ClerkMetricLabels {
    /// Creates the labels for `target` and the Clerk's `factory_context`.
    fn new(target: &Target, factory_context: ClerkFactoryContext) -> ClerkMetricLabels {
        let target_labels = TargetMetricLabels::from_target(target);
        ClerkMetricLabels {
            targetCluster: target_labels.targetCluster,
            targetName: target_labels.targetName,
            targetInstanceId: target_labels.targetInstanceId,
            factoryContext: factory_context.to_string(),
        }
    }
}

/// Prometheus labels for the getStubForKey call-count metric. Extends [`ClerkMetricLabels`] with
/// `secondaryKeyProvided`, which tracks whether the call supplied a secondary `SliceKey` (i.e. was
/// a two-level sharding lookup) or not.
///
/// The label values are camel case to keep parity with the Scala counterpart in
/// `dicer/client/src/ClerkMetrics.scala`.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
struct GetStubForKeyMetricLabels {
    /// The cluster URI of the target, or empty if the target names no cluster.
    targetCluster: String,
    /// The name of the target.
    targetName: String,
    /// The instance ID of the target, or empty if the target has none.
    targetInstanceId: String,
    /// The factory context of the Clerk that recorded the metric.
    factoryContext: String,
    /// Whether the call supplied a secondary key.
    secondaryKeyProvided: bool,
}

impl GetStubForKeyMetricLabels {
    /// Creates the labels for `target` and the Clerk's `factory_context`, with
    /// secondaryKeyProvided set to `secondary_key_provided`.
    fn new(
        target: &Target,
        factory_context: ClerkFactoryContext,
        secondary_key_provided: bool,
    ) -> GetStubForKeyMetricLabels {
        let clerk_metric_labels = ClerkMetricLabels::new(target, factory_context);
        GetStubForKeyMetricLabels {
            targetCluster: clerk_metric_labels.targetCluster,
            targetName: clerk_metric_labels.targetName,
            targetInstanceId: clerk_metric_labels.targetInstanceId,
            factoryContext: clerk_metric_labels.factoryContext,
            secondaryKeyProvided: secondary_key_provided,
        }
    }
}

/// Prometheus labels for the get_next_stub_for_key call-count metric, split by returned resource
/// type.
#[derive(Clone, Debug, Hash, PartialEq, Eq, EncodeLabelSet)]
#[allow(non_snake_case)]
struct GetNextStubForKeyMetricLabels {
    /// The cluster URI of the target, or empty if the target names no cluster.
    targetCluster: String,
    /// The name of the target.
    targetName: String,
    /// The instance ID of the target, or empty if the target has none.
    targetInstanceId: String,
    /// The factory context of the Clerk that recorded the metric.
    factoryContext: String,
    /// The label value of the [`ResourceType`] the call returned.
    resourceType: &'static str,
}

impl GetNextStubForKeyMetricLabels {
    /// Creates the labels for `target` and the Clerk's `factory_context`, with the resourceType
    /// label taken from `resource_type`.
    fn new(
        target: &Target,
        factory_context: ClerkFactoryContext,
        resource_type: ResourceType,
    ) -> GetNextStubForKeyMetricLabels {
        let labels = ClerkMetricLabels::new(target, factory_context);
        GetNextStubForKeyMetricLabels {
            targetCluster: labels.targetCluster,
            targetName: labels.targetName,
            targetInstanceId: labels.targetInstanceId,
            factoryContext: labels.factoryContext,
            resourceType: resource_type.label(),
        }
    }
}

counter!(
    DICER_CLERK_GETSTUBFORKEY_CALL_COUNT,
    "The number of times Clerk was called to get a stub for a key",
    GetStubForKeyMetricLabels
);

counter!(
    DICER_CLERK_CREATED_TOTAL,
    "The number of Clerk instances created in this process. Incremented once per Clerk \
     construction, labeled by the target and the entry point used to create the Clerk.",
    ClerkMetricLabels
);

counter!(
    DICER_CLERK_GETNEXTSTUBFORKEY_CALL_COUNT,
    "The number of getNextStubForKey calls",
    GetNextStubForKeyMetricLabels
);

// The histogram observes every `get_next_stub_for_key` picked resource count, which will inflate
// the histogram distribution towards 1. For example, if at the time of recording this metric,
// `RetryTokenImpl::picked_resources().len() == 5`, the samples observed so far would've been
// [1, 2, 3, 4]. Ideally, only the successful attempt's picked_resources get reported, but that
// information is unknown at the Clerk's layer.
histogram!(
    DICER_CLERK_GETNEXTSTUBFORKEY_PICKED_RESOURCE_COUNT_HISTOGRAM,
    "The number of resources picked so far at a getNextStubForKey call",
    [1.0, 2.0, 4.0, 6.0, 8.0, 10.0],
    ClerkMetricLabels
);

/// Prometheus metrics for the Clerk.
///
/// Each [`ClerkMetrics`] instance is associated with a specific [`Target`] and
/// [`ClerkFactoryContext`], and memoizes labeled metric children for that combination.
pub struct ClerkMetrics {
    /// Memoized child counter for the [`Clerk::get_stub_for_key`] call count metric, for calls that
    /// supplied a secondary `SliceKey` (two-level sharding lookups).
    get_stub_for_key_call_count_with_secondary_key_child: Counter,
    /// Memoized child counter for the [`Clerk::get_stub_for_key`] call count metric, for calls that
    /// did not supply a secondary `SliceKey`.
    get_stub_for_key_call_count_without_secondary_key_child: Counter,
    /// Memoized child counter for Clerk creation events on this (target, factory context).
    clerk_created_total_child: Counter,
    // Memoize the get_next_stub_for_key call-count children for the given
    // (`target`, `factory_context`), split by the returned resource type.
    get_next_stub_for_key_call_count_assigned_resource_child: Counter,
    get_next_stub_for_key_call_count_fallback_resource_child: Counter,
    get_next_stub_for_key_call_count_random_assigned_resource_child: Counter,
    // Memoize the histogram child for the number of resources picked so far at each
    // `get_next_stub_for_key` call for the given (`target`, `factory_context`).
    get_next_stub_for_key_picked_resource_count_histogram_child: Histogram,
}

impl ClerkMetrics {
    /// Creates a new [`ClerkMetrics`] instance for the given target and factory context,
    /// resolving the labeled metric children once at construction time.
    pub fn new(target: &Target, factory_context: ClerkFactoryContext) -> ClerkMetrics {
        let labels = ClerkMetricLabels::new(target, factory_context);
        ClerkMetrics {
            get_stub_for_key_call_count_with_secondary_key_child:
                DICER_CLERK_GETSTUBFORKEY_CALL_COUNT.get_or_create_owned(
                    &GetStubForKeyMetricLabels::new(target, factory_context, true),
                ),
            get_stub_for_key_call_count_without_secondary_key_child:
                DICER_CLERK_GETSTUBFORKEY_CALL_COUNT.get_or_create_owned(
                    &GetStubForKeyMetricLabels::new(target, factory_context, false),
                ),
            clerk_created_total_child: DICER_CLERK_CREATED_TOTAL.get_or_create_owned(&labels),
            get_next_stub_for_key_call_count_assigned_resource_child:
                DICER_CLERK_GETNEXTSTUBFORKEY_CALL_COUNT.get_or_create_owned(
                    &GetNextStubForKeyMetricLabels::new(
                        target,
                        factory_context,
                        ResourceType::AssignedResource,
                    ),
                ),
            get_next_stub_for_key_call_count_fallback_resource_child:
                DICER_CLERK_GETNEXTSTUBFORKEY_CALL_COUNT.get_or_create_owned(
                    &GetNextStubForKeyMetricLabels::new(
                        target,
                        factory_context,
                        ResourceType::FallbackResource,
                    ),
                ),
            get_next_stub_for_key_call_count_random_assigned_resource_child:
                DICER_CLERK_GETNEXTSTUBFORKEY_CALL_COUNT.get_or_create_owned(
                    &GetNextStubForKeyMetricLabels::new(
                        target,
                        factory_context,
                        ResourceType::RandomAssignedResource,
                    ),
                ),
            get_next_stub_for_key_picked_resource_count_histogram_child:
                DICER_CLERK_GETNEXTSTUBFORKEY_PICKED_RESOURCE_COUNT_HISTOGRAM
                    .get_or_create_owned(&labels),
        }
    }

    /// Increments the counter tracking the number of times [`Clerk::get_stub_for_key`] was called
    /// without a secondary `SliceKey` (a single-level sharding lookup).
    pub fn increment_get_stub_for_key_call_count_without_secondary_key(&self) {
        self.get_stub_for_key_call_count_without_secondary_key_child
            .inc();
    }

    /// Increments the counter tracking the number of times `get_stub_for_key_two_level` was called
    /// with a secondary `SliceKey` (a two-level sharding lookup).
    pub fn increment_get_stub_for_key_call_count_with_secondary_key(&self) {
        self.get_stub_for_key_call_count_with_secondary_key_child
            .inc();
    }

    /// Records one Clerk creation event.
    pub fn increment_clerk_created_count(&self) {
        self.clerk_created_total_child.inc();
    }

    /// Increments the get_next_stub_for_key call counter for the returned resource type.
    ///
    /// # Arguments
    ///
    /// * `resource_type` - the type of resource the call returned.
    pub fn increment_get_next_stub_for_key_call_count(&self, resource_type: ResourceType) {
        let counter: &Counter = match resource_type {
            ResourceType::AssignedResource => {
                &self.get_next_stub_for_key_call_count_assigned_resource_child
            }
            ResourceType::FallbackResource => {
                &self.get_next_stub_for_key_call_count_fallback_resource_child
            }
            ResourceType::RandomAssignedResource => {
                &self.get_next_stub_for_key_call_count_random_assigned_resource_child
            }
        };
        counter.inc();
    }

    /// Observes the number of resources picked so far at a get_next_stub_for_key call.
    ///
    /// # Arguments
    ///
    /// * `picked_resource_count` - the number of resources picked so far.
    pub fn observe_get_next_stub_for_key_picked_resource_count(
        &self,
        picked_resource_count: usize,
    ) {
        self.get_next_stub_for_key_picked_resource_count_histogram_child
            .observe(picked_resource_count as f64);
    }
}
