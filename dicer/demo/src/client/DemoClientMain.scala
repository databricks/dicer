package com.databricks.dicer.demo.client

import java.util.concurrent.TimeoutException

import scala.concurrent.{Await, Future}
import scala.concurrent.duration._
import scala.util.Random
import scala.util.control.NonFatal

import io.grpc.{Grpc, InsecureChannelCredentials, ManagedChannelBuilder, StatusRuntimeException}

import com.databricks.DatabricksMain
import com.databricks.api.proto.dicer.demo.{
  DemoServiceGrpc,
  DeleteValueRequestP,
  DeleteValueResponseP,
  GetValueRequestP,
  GetValueResponseP,
  PutValueRequestP,
  PutValueResponseP
}
import com.databricks.caching.util.{PrefixLogger, ServerConf}
import com.databricks.conf.Config
import com.databricks.conf.trusted.ProjectConf
import com.databricks.dicer.demo.common.DemoCommon
import com.databricks.dicer.external.{Clerk, ClerkConf, ResourceAddress, SliceKey, Target}
import com.databricks.rpc.tls.{TLSOptions, TLSOptionsMigration}

/** Configuration for the demo client. */
class DemoClientConf(projectName: String, rawConfig: Config)
    extends ProjectConf(projectName, rawConfig)
    with ClerkConf
    with ServerConf {

  // SSL configuration is read from databricks.rpc.cert/key/truststore via ServerConf.
  // When those config keys are set, sslArgs will be populated and SSL will be enabled.
  override def dicerTlsOptions: Option[TLSOptions] = TLSOptionsMigration.convert(sslArgs)
}

/**
 * DemoClient demonstrates a Dicer-aware client.
 *
 * This client:
 * - Uses the Clerk to discover which server owns each key
 * - Continuously sends random operations (GET, PUT, DELETE) for random keys (0-9999)
 * - Operation distribution: 60% GET, 30% PUT, 10% DELETE
 * - Load shifts every 60 seconds to simulate changing access patterns
 * - Logs operation type, latency, and response information
 */
object DemoClientMain extends DatabricksMain("dicer-demo-client") {
  private val prefixLogger = PrefixLogger.create(getClass, "")

  /** Total number of keys that we will send requests for (0 to NUM_KEYS-1). */
  private val NUM_KEYS: Int = 10000

  /** Maximum queries per second the client will send across all servers. */
  private val MAX_QPS: Int = 1000

  /** Minimum delay between requests to stay under the max QPS. */
  private val MIN_DELAY: FiniteDuration = 1.second / MAX_QPS

  /** How long to wait for the Clerk to receive its initial assignment before giving up. */
  private val CLERK_READY_TIMEOUT: FiniteDuration = 60.seconds

  /** How long to wait for the response to a single request to the demo server. */
  private val REQUEST_TIMEOUT: FiniteDuration = 5.seconds

  /** DNS name that TLS connections to the demo server verify its certificate against. */
  private val SERVER_TLS_DOMAIN_NAME: String = "demo-server.demo-server.svc.cluster.local"

  /**
   * Simulate changing access patterns over time. The client is single-threaded so we don't need to
   * lock this state.
   */
  private val loadShifter = new LoadShifter(numKeys = NUM_KEYS)

  /** Random generator for keys and operations. */
  private val random: Random = new Random()

  override def wrappedMain(args: Array[String]): Unit = {
    val conf = new DemoClientConf("dicer-demo-client", rawConfig)
    val target = Target(DemoCommon.TARGET_NAME)

    // Get the Slicelet hostname from environment variable.
    // In Kubernetes, this would be the ClusterIP service name for the DemoServer.
    val sliceletHostName: String = Option(System.getenv("SLICELET_HOST"))
      .getOrElse(throw new IllegalStateException("SLICELET_HOST environment variable must be set"))

    logger.info(s"Creating Clerk for ${DemoCommon.TARGET_NAME}, connecting to $sliceletHostName")

    // The stub factory creates a gRPC stub to each server URI.
    // When TLS is configured, use secure channel; otherwise use plaintext.
    //
    // For TLS connections, we use overrideAuthority() because:
    // - Slicelets register using pod IP addresses (e.g., https://10.244.0.9:8080)
    // - Server certificates contain DNS SANs (demo-server.demo-server.svc.cluster.local)
    // - overrideAuthority() tells gRPC to verify against the DNS name instead of the IP
    val stubFactory: ResourceAddress => DemoServiceGrpc.DemoServiceStub = { resourceAddress =>
      val uri = resourceAddress.uri
      val channelBuilder: ManagedChannelBuilder[_] = conf.dicerTlsOptions match {
        case Some(tlsOptions) =>
          Grpc
            .newChannelBuilderForAddress(uri.getHost, uri.getPort, tlsOptions.channelCredentials())
            .overrideAuthority(SERVER_TLS_DOMAIN_NAME)
        case None =>
          Grpc.newChannelBuilderForAddress(
            uri.getHost,
            uri.getPort,
            InsecureChannelCredentials.create()
          )
      }
      DemoServiceGrpc.stub(channelBuilder.build())
    }

    // Create the Clerk which will connect to Slicelets to learn about assignments.
    val clerk: Clerk[DemoServiceGrpc.DemoServiceStub] =
      Clerk.create(conf, target, sliceletHostName, stubFactory)

    logger.info("Waiting for Clerk to be ready...")
    // Wait for up to 60 seconds for the initial assignment to be received, throws if this times
    // out. For this use case we take a hard dependency on being able to route requests to the
    // demo-server, if that is undesirable then this can be skipped and instead handle the case of
    // `Clerk.getStubForKey` returning `None`.
    Await.result(clerk.ready, CLERK_READY_TIMEOUT)
    logger.info("Clerk is ready, starting request loop")

    runRequestLoop(clerk)
  }

  /**
   * Sends requests for random keys through `clerk`, at most MAX_QPS per second. Never returns.
   *
   * @param clerk Clerk that finds the server for each key
   */
  private def runRequestLoop(clerk: Clerk[DemoServiceGrpc.DemoServiceStub]): Unit = {
    var requestNumber: Long = 0L
    while (true) {
      val startTime: Long = System.currentTimeMillis()
      requestNumber += 1
      val key: Long = pickKey()

      // Randomly select operation: 60% GET, 30% PUT, 10% DELETE.
      val opSelection: Double = random.nextDouble()
      val operation: Operation =
        if (opSelection < 0.60) Operation.GET
        else if (opSelection < 0.90) Operation.PUT
        else Operation.DELETE

      sendAndLogRequest(clerk, requestNumber, operation, key)

      // Rate limiting: sleep to maintain target QPS.
      val iterationDurationMillis: Long = System.currentTimeMillis() - startTime
      if (iterationDurationMillis < MIN_DELAY.toMillis) {
        Thread.sleep(MIN_DELAY.toMillis - iterationDurationMillis)
      }
    }
  }

  /** Picks a key in [0, NUM_KEYS) non-uniformly at random, shifted by [[loadShifter]]. */
  private def pickKey(): Long = {
    val uniform: Double = random.nextDouble()
    // Bias the keys towards lower values (simulating a non-uniform key distribution).
    val baseKey: Long = (NUM_KEYS * math.pow(uniform, 4.0)).toLong
    loadShifter.shiftKey(baseKey)
  }

  /**
   * Sends `operation` for `key` to the server that `clerk` picks, and logs the outcome.
   *
   * @param clerk Clerk that finds the server for `key`
   * @param requestNumber Sequence number of this request, for the log
   * @param operation Operation to send
   * @param key Key to send the operation for
   */
  private def sendAndLogRequest(
      clerk: Clerk[DemoServiceGrpc.DemoServiceStub],
      requestNumber: Long,
      operation: Operation,
      key: Long): Unit = {
    val startTime: Long = System.currentTimeMillis()
    val sliceKey: SliceKey = DemoCommon.toSliceKey(key)
    clerk.getStubForKey(sliceKey) match {
      case Some(stub) =>
        try {
          val logDetails: String = callServer(stub, operation, key)
          val latencyMs: Long = System.currentTimeMillis() - startTime
          prefixLogger.info(
            f"Request #$requestNumber: Op=$operation%6s, $logDetails, Latency=${latencyMs}ms",
            every = 1.second
          )
        } catch {
          case NonFatal(e) =>
            val latencyMs: Long = System.currentTimeMillis() - startTime
            prefixLogger.error(
              f"Request #$requestNumber: Op=$operation%6s, Key=$key%4d, " +
              s"ERROR: ${e.getMessage}, Latency=${latencyMs}ms"
            )
        }

      case None =>
        prefixLogger.error(
          f"Request #$requestNumber: Op=$operation%6s, Key=$key%4d. " +
          s"Unexpected: could not get stub for key even though Clerk is ready",
          every = 1.second
        )
    }
  }

  /**
   * Sends `operation` for `key` through `stub`, and returns the request details to log.
   *
   * @param stub Stub for the server that owns `key`
   * @param operation Operation to send
   * @param key Key to send the operation for
   */
  @throws[TimeoutException]("if the server does not respond within REQUEST_TIMEOUT")
  @throws[StatusRuntimeException]("if the request fails")
  private def callServer(
      stub: DemoServiceGrpc.DemoServiceStub,
      operation: Operation,
      key: Long): String = {
    operation match {
      case Operation.GET =>
        val request: GetValueRequestP = GetValueRequestP(key = Some(key))
        val responseFuture: Future[GetValueResponseP] = stub.getValue(request)
        val response: GetValueResponseP = Await.result(responseFuture, REQUEST_TIMEOUT)
        f"Key=$key%4d, Value=${response.value}"

      case Operation.PUT =>
        val value: String = s"Value-$key-${System.currentTimeMillis()}"
        val request: PutValueRequestP = PutValueRequestP(key = Some(key), value = Some(value))
        val responseFuture: Future[PutValueResponseP] = stub.putValue(request)
        Await.result(responseFuture, REQUEST_TIMEOUT)
        f"Key=$key%4d, Value=$value"

      case Operation.DELETE =>
        val request: DeleteValueRequestP = DeleteValueRequestP(key = Some(key))
        val responseFuture: Future[DeleteValueResponseP] = stub.deleteValue(request)
        Await.result(responseFuture, REQUEST_TIMEOUT)
        f"Key=$key%4d"
    }
  }
}

/** Enum for operations on the demo server. */
sealed trait Operation
object Operation {
  case object GET extends Operation
  case object PUT extends Operation
  case object DELETE extends Operation
}

/**
 * LoadShifter applies a shifting offset to keys to simulate changing access patterns over time.
 * The offset changes periodically (every 60 seconds) to simulate how real-world
 * workloads may shift their access patterns over time. NOT thread-safe.
 *
 * @param numKeys Total number of keys in the keyspace
 */
class LoadShifter(numKeys: Int) {

  /** How often to shift the load pattern, in milliseconds (60 seconds). */
  private val SHIFT_INTERVAL_MS: Long = 60000

  private val prefixLogger = PrefixLogger.create(getClass, "")

  /** The last time the load was shifted. */
  private var lastShiftTime: Long = System.currentTimeMillis()

  /** Current offset added to keys to simulate shifting access patterns. */
  private var keyOffset: Long = 0L

  /**
   * Applies a shifting offset to the base key. The offset changes periodically
   * to simulate changing access patterns over time.
   *
   * @param baseKey The original key to shift
   * @return The shifted key, wrapped around to stay within [0, numKeys)
   */
  def shiftKey(baseKey: Long): Long = {
    val currentTime: Long = System.currentTimeMillis()
    if (currentTime - lastShiftTime >= SHIFT_INTERVAL_MS) {
      keyOffset = currentTime.hashCode().abs % numKeys
      lastShiftTime = currentTime
      prefixLogger.info(s"Load shifted: new offset = $keyOffset")
    }
    (baseKey + keyOffset) % numKeys
  }
}
