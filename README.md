# vertx_pool_queue_pending metric leak when pool connection acquisition fails

## Bug Report for eclipse-vertx/vertx-sql-client

---

### Title

`vertx_pool_queue_pending` grows indefinitely when pool connection acquisition fails — `PoolMetrics.rejected()` never called

### Version

- Vert.x: 4.5.15 (also present on `master` / 5.x)
- Java: 11+
- DB driver: vertx-pg-client (but affects all SQL client drivers)

### Description

When pool connection acquisition fails (e.g. database offline, network error, auth failure), `SqlConnectionPool.enqueueMetric()` calls `PoolMetrics.submitted()` to record a queued task, but on failure none of the code paths call `PoolMetrics.rejected()` to signal that the task was rejected. This causes the Micrometer gauge `vertx_pool_queue_pending` to increment on every failed query and **never decrement**, growing indefinitely.

The issue exists in both `execute()` and `acquire()` methods of `SqlConnectionPool`.

### Root Cause

In `SqlConnectionPool.java`:

**`execute()` method:**
```java
public <R> Future<R> execute(ContextInternal context, CommandBase<R> cmd) {
    Promise<Lease<PooledConnection>> p = context.promise();
    Object queueMetric = enqueueMetric();   // <-- calls metrics.submitted()
    pool.acquire(context, 0, p);
    return p.future().compose(lease -> {
        Object useMetric = dequeueAndBeginUse(queueMetric);  // <-- only called on SUCCESS
        // ...
    });
    // compose() has no failure mapper — queueMetric is leaked on failure
}
```

The `compose()` only has a success mapper. When connection acquisition fails, `queueMetric` is never passed to `metrics.rejected()` or `metrics.begin()`, so the pending counter stays incremented.

**`acquire()` method — same pattern in 3 places:**
1. When `ar.failed()` (direct acquisition failure) — no `rejected()` call
2. When `afterAcquire` hook fails — no `rejected()` call
3. When timeout cancellation succeeds — no `rejected()` call

### Expected Behavior

`vertx_pool_queue_pending` should return to `0` after each failed query, because the queued task was rejected (never began execution).

### Actual Behavior

`vertx_pool_queue_pending` increments by `1` on every failed query and never decreases. After N failed queries, the gauge reads N.

### Reproducer

A minimal reproducer is included in this directory. No database is needed.

```bash
cd vertx-pool-metric-reproducer
mvn compile exec:java
```

**Output (Vert.x 4.5.15):**
```
=== Vert.x Pool Metric Leak Reproducer ===
Sending 5 queries to an unreachable database...

Attempt 1: failed=true  vertx_pool_queue_pending=1
Attempt 2: failed=true  vertx_pool_queue_pending=2
Attempt 3: failed=true  vertx_pool_queue_pending=3
Attempt 4: failed=true  vertx_pool_queue_pending=4
Attempt 5: failed=true  vertx_pool_queue_pending=5

--- Final metric state ---
vertx_pool_queue_pending = 5

BUG CONFIRMED: vertx_pool_queue_pending should be 0 but is 5
PoolMetrics.rejected() is never called when connection acquisition fails.
```

### Suggested Fix

Add a `rejectMetric()` helper and call it in all failure paths:

```java
private void rejectMetric(Object metric) {
    if (metrics != null && metric != NO_METRICS) {
        metrics.rejected(metric);
    }
}
```

**In `execute()`** — add a failure mapper to `compose()`:
```java
return p.future().compose(lease -> {
    // ... success path (unchanged)
}, err -> {
    rejectMetric(queueMetric);
    return Future.failedFuture(err);
});
```

**In `acquire()` — 3 locations in `PoolRequest`:**
1. `handle()` when `ar.failed()` → add `rejectMetric(queueMetric)` before `handler.handle(...)`
2. `handle()` when `afterAcquire` fails → add `rejectMetric(queueMetric)` before `handler.handle(...)`
3. `onEnqueue()` on timeout cancel → add `rejectMetric(queueMetric)` before `handler.handle(...)`

### Additional Note

In `acquire()`'s `afterAcquire` failure path, there is also a pre-existing bug:
```java
handler.handle(Future.failedFuture(ar.cause()));  // ar is the SUCCESS result (outer)
```
should be:
```java
handler.handle(Future.failedFuture(ar2.cause())); // ar2 is the afterAcquire FAILURE
```
