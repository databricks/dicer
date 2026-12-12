package com.databricks.dicer.external.javaapi;

import static com.databricks.dicer.external.javaapi.SliceTestUtils.fp;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.databricks.backend.common.util.CurrentProject;
import com.databricks.rpc.tls.JTLSOptions;
import com.databricks.testing.DatabricksJavaTest;
import com.google.common.collect.ImmutableList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ClerkTest extends DatabricksJavaTest {

  /** The target used in tests. */
  private static final Target target = new Target("test-target");

  /** The java test environment. */
  private static final DicerTestEnvironment testEnv = DicerTestEnvironment.create();

  @BeforeAll
  static void BeforeAll() {
    // Initialize the project context. Required for configuration loading.
    CurrentProject.initializeProject("test");
  }

  @AfterAll
  static void afterAll() {
    testEnv.stop();
  }

  @Test
  public void testClerkGetStubForKey() {
    // Test plan: Verify that Clerk correctly tracks assignment changes and returns appropriate
    // stubs. First, create an assignment distributing slices across two slicelets and verify
    // stubs point to the correct targets. Then change the assignment and verify stubs reflect the
    // change.
    int selfPort1 = 1111;
    int selfPort2 = 2222;
    Slicelet slicelet1 = testEnv.createSlicelet(target);
    slicelet1.start(selfPort1, Optional.empty());
    Slicelet slicelet2 = testEnv.createSlicelet(target);
    slicelet2.start(selfPort2, Optional.empty());

    // Create specific slice keys for testing.
    SliceKey fili = fp("Fili");
    Slice sliceMinFili = Slice.create(SliceKey.MIN, fili);
    Slice sliceFiliInf = Slice.create(fili, InfinitySliceKey.INSTANCE);

    // Create initial assignment:
    // - ["", "Fili") -> slicelet1
    // - ["Fili", Inf) -> slicelet2
    TestAssignmentBuilder builder1 = new TestAssignmentBuilder();
    builder1.add(sliceMinFili, slicelet1).add(sliceFiliInf, slicelet2);
    testEnv.setAndFreezeAssignment(target, builder1.build());

    // Connect to a slicelet.
    ClerkConfig clerkConfig =
        testEnv.setConnectionConfigForNewClerk(ClerkConfig.builder(), slicelet1).build();
    Clerk<ResourceAddress> clerk =
        Clerk.create(clerkConfig, target, "localhost", Function.identity());

    // Verify that the stub is created against the correct slicelet.
    waitUntilAsserted(
        () -> {
          Optional<ResourceAddress> resourceAddress1Opt = clerk.getStubForKey(SliceKey.MIN);
          assertThat(resourceAddress1Opt).isPresent();
          assertThat(resourceAddress1Opt.get().toString().contains(selfPort1 + "")).isTrue();
          Optional<ResourceAddress> resourceAddress2Opt = clerk.getStubForKey(fili);
          assertThat(resourceAddress2Opt).isPresent();
          assertThat(resourceAddress2Opt.get().toString().contains(selfPort2 + "")).isTrue();
        });

    // Change the assignment, assign the full range to slicelet2:
    // - ["", Inf) -> slicelet2
    TestAssignmentBuilder builder2 = new TestAssignmentBuilder();
    builder2.add(Slice.FULL, slicelet2);
    testEnv.setAndFreezeAssignment(target, builder2.build());

    // Verify that the stub is created against the new assigned slicelet.
    waitUntilAsserted(
        () -> {
          Optional<ResourceAddress> resourceAddress1Opt = clerk.getStubForKey(SliceKey.MIN);
          assertThat(resourceAddress1Opt).isPresent();
          assertThat(resourceAddress1Opt.get().toString().contains(selfPort2 + "")).isTrue();
          Optional<ResourceAddress> resourceAddress2Opt = clerk.getStubForKey(fili);
          assertThat(resourceAddress2Opt).isPresent();
          assertThat(resourceAddress2Opt.get().toString().contains(selfPort2 + "")).isTrue();
        });

    testEnv.stopSlicelet(slicelet1);
    testEnv.stopSlicelet(slicelet2);
    testEnv.stopClerk(clerk);
  }

  @Test
  public void testClerkGetAllStubsForKey() {
    // Test plan: Verify that getAllStubsForKey returns every replica in varying orders and tracks
    // assignment changes. Assign a slice to three Slicelets and check that each call returns all
    // three stubs. Call 20 times and check that the results come in more than one order. Replace
    // the assignment with one replica and check that later calls return only that replica. Check
    // that a result from the first assignment keeps its original contents.
    Target replicatedTarget = new Target("all-stubs-test");
    Slicelet slicelet1 = testEnv.createSlicelet(replicatedTarget);
    slicelet1.start(1111, Optional.empty());
    Slicelet slicelet2 = testEnv.createSlicelet(replicatedTarget);
    slicelet2.start(2222, Optional.empty());
    Slicelet slicelet3 = testEnv.createSlicelet(replicatedTarget);
    slicelet3.start(3333, Optional.empty());
    TestAssignmentBuilder replicatedBuilder = new TestAssignmentBuilder();
    replicatedBuilder.add(Slice.FULL, ImmutableList.of(slicelet1, slicelet2, slicelet3));
    TestAssignmentHandle handle =
        testEnv.setAndFreezeAssignment(replicatedTarget, replicatedBuilder.build());
    ClerkConfig config =
        testEnv.setConnectionConfigForNewClerk(ClerkConfig.builder(), slicelet1).build();
    Clerk<ResourceAddress> clerk =
        Clerk.create(config, replicatedTarget, "localhost", Function.identity());
    waitUntilAsserted(() -> assertThat(testEnv.hasReceivedAtLeast(handle, clerk)).isTrue());

    List<ResourceAddress> previousStubs = clerk.getAllStubsForKey(SliceKey.MIN);
    assertThat(previousStubs)
        .extracting(address -> address.uri().getPort())
        .containsExactlyInAnyOrder(1111, 2222, 3333);

    // Three replicas have six orders. A uniform shuffle gives the same order on all 20 calls with
    // probability (1/6)^19, which is below 1e-14.
    Set<List<ResourceAddress>> orders = new HashSet<>();
    for (int i = 0; i < 20; i++) {
      List<ResourceAddress> stubs = clerk.getAllStubsForKey(SliceKey.MIN);
      assertThat(stubs).containsExactlyInAnyOrderElementsOf(previousStubs);
      orders.add(stubs);
    }
    assertThat(orders).hasSizeGreaterThan(1);

    TestAssignmentBuilder builder = new TestAssignmentBuilder();
    builder.add(Slice.FULL, slicelet2);
    TestAssignmentHandle updatedHandle =
        testEnv.setAndFreezeAssignment(replicatedTarget, builder.build());
    waitUntilAsserted(() -> assertThat(testEnv.hasReceivedAtLeast(updatedHandle, clerk)).isTrue());
    assertThat(clerk.getAllStubsForKey(SliceKey.MIN))
        .extracting(address -> address.uri().getPort())
        .containsExactly(2222);
    assertThat(previousStubs)
        .extracting(address -> address.uri().getPort())
        .containsExactlyInAnyOrder(1111, 2222, 3333);

    testEnv.stopClerk(clerk);
    testEnv.stopSlicelet(slicelet1);
    testEnv.stopSlicelet(slicelet2);
    testEnv.stopSlicelet(slicelet3);
  }

  @Test
  public void testClerkGetAllStubsForKeyBeforeAssignment() {
    // Test plan: Verify that getAllStubsForKey returns empty without calling the stub factory
    // before the Clerk has an assignment. Connect a Clerk to an unavailable Slicelet, then call the
    // method.
    Clerk<ResourceAddress> clerk =
        Clerk.create(
            ClerkConfig.builder().setSliceletPort(1).build(),
            new Target("all-stubs-not-ready-test"),
            "localhost",
            address -> {
              throw new AssertionError("The stub factory must not run without an assignment");
            });
    assertThat(clerk.getAllStubsForKey(SliceKey.MIN)).isEmpty();
    testEnv.stopClerk(clerk);
  }

  @Test
  public void testClerkGetAllStubsForKeyPropagatesFactoryErrors() {
    // Test plan: Verify that getAllStubsForKey propagates stub factory exceptions. Use a stub
    // factory that throws, wait for an assignment, then call the method.
    Target failureTarget = new Target("all-stubs-factory-failure-test");
    Slicelet slicelet = testEnv.createSlicelet(failureTarget);
    slicelet.start(1111, Optional.empty());
    ClerkConfig config =
        testEnv.setConnectionConfigForNewClerk(ClerkConfig.builder(), slicelet).build();
    Clerk<ResourceAddress> clerk =
        Clerk.create(
            config,
            failureTarget,
            "localhost",
            address -> {
              throw new IllegalStateException("Stub factory failed");
            });
    assertThatNoException().isThrownBy(() -> clerk.ready().toCompletableFuture().get());
    assertThatThrownBy(() -> clerk.getAllStubsForKey(SliceKey.MIN))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Stub factory failed");
    testEnv.stopClerk(clerk);
    testEnv.stopSlicelet(slicelet);
  }

  @Test
  public void testBuilderWithTlsOptions() {
    // Test plan: Verify that setTlsOptions on the Java builder propagates through to the
    // underlying ClerkConfImpl. Build with a known JTLSOptions and confirm
    // clerkTlsOptions returns the equivalent Scala TLSOptions.
    JTLSOptions jTlsOptions = JTLSOptions.builder().build();
    ClerkConfig.Builder builder = ClerkConfig.builder();
    ClerkConfig config = builder.setTlsOptions(jTlsOptions).build();
    assertThat(DicerClientConfigTestInterop.clerkTlsOptions(config).get())
        .isEqualTo(jTlsOptions.toTLSOptions());
  }

  @Test
  public void testBuilderWithoutTlsOptions() {
    // Test plan: Verify that building a ClerkConfig without calling setTlsOptions results
    // in no TLS options on the underlying ClerkConfImpl. Also verify that reusing the same
    // builder produces distinct config instances.
    ClerkConfig.Builder builder = ClerkConfig.builder();
    ClerkConfig config1 = builder.build();
    ClerkConfig config2 = builder.build();
    assertThat(DicerClientConfigTestInterop.clerkTlsOptions(config1).isEmpty()).isTrue();
    assertThat(DicerClientConfigTestInterop.clerkTlsOptions(config2).isEmpty()).isTrue();
    assertThat(config1).isNotSameAs(config2);
  }

  @Test
  public void testSetSliceletPortRejectsNonPositive() {
    // Test plan: Verify that setSliceletPort validates port values eagerly at set time.
    // Non-positive values should throw IllegalArgumentException, while a positive value should
    // succeed without exception.
    assertThatThrownBy(() -> ClerkConfig.builder().setSliceletPort(0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("sliceletPort must be positive");
    assertThatThrownBy(() -> ClerkConfig.builder().setSliceletPort(-1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("sliceletPort must be positive");
    assertThatNoException().isThrownBy(() -> ClerkConfig.builder().setSliceletPort(8080));
  }

  @Test
  public void testClerkReady() {
    // Test plan: Create a slicelet and clerk, call ready() to get the readiness CompletionStage,
    // and verify it completes without throwing an exception.
    Slicelet slicelet = testEnv.createSlicelet(target);
    slicelet.start(1111, Optional.empty());
    ClerkConfig clerkConfig =
        testEnv.setConnectionConfigForNewClerk(ClerkConfig.builder(), slicelet).build();
    Clerk<ResourceAddress> clerk =
        Clerk.create(clerkConfig, target, "localhost", Function.identity());
    CompletionStage<Void> readiness = clerk.ready();
    // Wait until ready completes without exception.
    assertThatNoException().isThrownBy(() -> readiness.toCompletableFuture().get());
    testEnv.stopSlicelet(slicelet);
    testEnv.stopClerk(clerk);
  }
}
