package io.vertx.reproducer;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.micrometer.MicrometerMetricsOptions;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;

/**
 * Reproducer for vertx_pool_queue_pending metric leak in Vert.x SQL Client.
 *
 * <p><b>Bug:</b> When pool connection acquisition fails (e.g. database offline, network error,
 * auth failure), {@code PoolMetrics.submitted()} is called but {@code PoolMetrics.rejected()}
 * is never called. This causes {@code vertx_pool_queue_pending} to grow indefinitely.
 *
 * <p><b>How to run:</b>
 * <pre>
 *   cd vertx-pool-metric-reproducer
 *   mvn compile exec:java
 * </pre>
 *
 * <p>No database is needed — the reproducer intentionally connects to a non-existent
 * PostgreSQL instance on localhost:15432 to simulate a database being offline.
 *
 * <p><b>Expected:</b> {@code vertx_pool_queue_pending} should return to 0 after each failed query.
 * <br><b>Actual:</b> {@code vertx_pool_queue_pending} increments by 1 on every failed query and never decreases.
 */
public class PoolMetricLeakReproducer {

  public static void main(String[] args) throws InterruptedException {
    PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

    Vertx vertx = Vertx.vertx(new VertxOptions()
      .setMetricsOptions(new MicrometerMetricsOptions()
        .setMicrometerRegistry(registry)
        .setEnabled(true)));

    // Connect to a non-existent database to guarantee connection failure
    PgConnectOptions connectOptions = new PgConnectOptions()
      .setHost("localhost")
      .setPort(15432)  // unlikely to have anything running here
      .setDatabase("nonexistent")
      .setUser("test")
      .setPassword("test");

    PgPool pool = PgPool.pool(vertx, connectOptions, new PoolOptions().setMaxSize(1));

    System.out.println("=== Vert.x Pool Metric Leak Reproducer ===");
    System.out.println("Sending 5 queries to an unreachable database...\n");

    for (int i = 1; i <= 5; i++) {
      final int attempt = i;
      pool.preparedQuery("SELECT 1").execute(ar -> {
        double pending = getGaugeValue(registry, "vertx.pool.queue.pending");
        System.out.printf("Attempt %d: failed=%b  vertx_pool_queue_pending=%.0f%n",
          attempt, ar.failed(), pending);

        if (attempt == 5) {
          System.out.println("\n--- Final metric state ---");
          System.out.printf("vertx_pool_queue_pending = %.0f%n", pending);
          System.out.println();
          if (pending > 0) {
            System.out.println("BUG CONFIRMED: vertx_pool_queue_pending should be 0 but is " + (int) pending);
            System.out.println("PoolMetrics.rejected() is never called when connection acquisition fails.");
          } else {
            System.out.println("OK: vertx_pool_queue_pending is 0 (bug is fixed in this version).");
          }

          pool.close();
          vertx.close();
        }
      });

      // Small delay so output is ordered
      Thread.sleep(500);
    }
  }

  private static double getGaugeValue(MeterRegistry registry, String name) {
    Gauge gauge = registry.find(name).gauge();
    return gauge != null ? gauge.value() : 0.0;
  }
}
