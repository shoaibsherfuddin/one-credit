# one-credit

**A payment ledger that credits once, however often it is told.**

Payment providers deliver notifications at least once: twice at the same moment, out of order, or again because your reply got lost. This Java service turns them into a double-entry ledger in PostgreSQL. The hardest case is a crash after the money is committed but before the sender hears about it:

```console
$ ./one-credit crash
1. Service running as process 87256. Delivering evt-1: payment pay-1 to shop of 1250
2. The process died after commit (exit 86). The sender got no reply.
3. Balance in the database: 1250
4. New process 87263. Delivering evt-1 again: {"status":"applied","detail":"credited 1250","replayed":true}
5. Balance in the database: 1250. Problems found: []

Credited once.
```

The process really dies: it is a separate JVM, stopped with `Runtime.halt` between the commit and the reply. The command exits with 0 if the balance is right, 1 if not, and 2 for a usage mistake.

## Run it

You need a JDK, version 21. The first run downloads Maven, the libraries and a real PostgreSQL 18, which runs from the project folder and listens on 127.0.0.1 only.

```console
$ git clone https://github.com/shoaibsherfuddin/one-credit && cd one-credit
$ ./one-credit crash
```

`./one-credit serve` starts the service on port 8903. Here a refund arrives before its payment, and then a key is reused with a different amount:

```console
$ send() { curl -s -H "Idempotency-Key: $1" -d "$2" localhost:8903/notifications; echo; }
$ send evt-7 '{"type":"refund","refund":"ref-1","payment":"pay-7","cents":200}'
{"status":"held","detail":"waiting for payment pay-7","replayed":false}
$ send evt-8 '{"type":"payment","payment":"pay-7","account":"cafe","cents":1000}'
{"status":"applied","detail":"credited 1000","replayed":false}
$ send evt-8 '{"type":"payment","payment":"pay-7","account":"cafe","cents":9000}'
{"status":"conflict","detail":"already recorded as: payment pay-7 to cafe of 1000","replayed":false}
$ curl localhost:8903/accounts/cafe
{"account":"cafe","cents":800}
$ curl localhost:8903/reconciliation
{"problems":[],"journals":2,"heldRefunds":0,"rejectedAfterHold":0,"conflicts":1}
```

The data stays in `.data/ledger`. If the service is stopped with `kill -9`, its PostgreSQL keeps running, and the next `serve` shuts that one down before it starts its own. While a service is running, a second `serve` is refused.

All payments, shops and amounts are fictional. Nothing here connects to a real provider.

## Compared with checking first

The usual first attempt looks up the key, credits, then saves the key. I sent the same 14,948 deliveries of 10,000 payments to both and compared 200 balances with a reference worked out from the events alone.

| Handler | Senders | Deliveries/s | p50 | p99 | Wrong accounts | Credited too much |
| --- | --- | --- | --- | --- | --- | --- |
| check, then act | 1 | 2,752 | 0.4 ms | 0.9 ms | 0 | 0 |
| one-credit | 1 | 2,495 | 0.5 ms | 0.8 ms | 0 | 0 |
| check, then act | 8 | 7,714 | 1.1 ms | 2.2 ms | **200 of 200** | 620,565.68 |
| one-credit | 8 | 6,088 | 1.3 ms | 3.0 ms | 0 | 0 |

With one sender the simple version is right, which is how it gets through testing. With refunds, reordering, reused keys and lost replies added, one-credit still matched every balance.

These are from one MacBook Air, with sender, service and database sharing it. macOS does not flush the drive's own cache by default. When it is told to, everything is slower and the order flips: one-credit handles 1,500 deliveries a second and check-then-act 722, because it commits once instead of twice. [Method and all numbers](docs/experiment.md).

## How it works

```mermaid
sequenceDiagram
    participant S as Sender
    participant A as Service
    participant D as PostgreSQL
    S->>A: evt-8, payment of 1000
    rect rgba(37, 125, 224, 0.12)
    note over A,D: one transaction
    A->>D: insert key evt-8 (a duplicate waits here)
    A->>D: lock payment pay-7
    A->>D: journal, two postings, balance
    A->>D: settle refunds that came early
    A->>D: store the answer
    end
    D-->>A: commit
    note over A: a crash here loses only the reply
    A-->>S: 200 applied
    S->>A: evt-8 again
    A-->>S: the stored answer, replayed
```

- **The key, the money and the answer commit together.** There is no moment when one exists without the others.
- **Simultaneous duplicates** meet at the primary key. The second insert waits for the first transaction. If that commits, the second replays its answer. If it rolls back, the second takes over.
- **A refund that arrives first** creates the payment's row and is held. Payment and refund lock the same row, so they cannot miss each other.
- **A known key with different data** changes nothing, returns 409 and is kept in a table for a person to look at. What counts is the meaning, not the bytes, so reordered JSON is still the same notification.
- **The same payment under a new key** is recognised by its own ID.

**Main tradeoff:** the work happens before the reply, so the sender waits for a commit. Queueing first would answer faster, but would need the same protection again behind the queue.

## What is guaranteed, and where

Inside PostgreSQL, even if the Java code had a bug:

- One payment or refund ID can be posted once (`UNIQUE (kind, source)`).
- Every journal's postings add up to zero, checked at commit, also when a posting is added to an old journal.
- Journals and postings cannot be updated, deleted or truncated.

The last two are triggers. A superuser can switch triggers off, and this service connects as one, so they stop mistakes and not an intruder.

By the transaction in `PostgresLedger`:

- An acknowledged notification is committed, and an unacknowledged one is safe to deliver again.
- Posted refunds never exceed their payment.
- The stored balance moves with its postings. `/reconciliation` checks this in one snapshot.

Not guaranteed:

- **Exactly-once delivery.** That does not exist here. Delivery is at least once and the effect happens once.
- Anything outside the database. An email or a call to another service would need its own protection.
- Survival of a lost disk. There is one server and no replica.
- A sender that gives up. If it stops retrying before it gets an answer, the notification may never arrive.

## Limits

- Amounts are whole cents in one unnamed currency.
- Keys are kept forever. A real system would expire them, and would have to decide what a very late duplicate means.
- Payments to one account wait for each other, because they update one balance. With full flushes that limits a single account to about 400 a second.
- A held refund waits indefinitely. Reconciliation counts them but nothing chases them.
- If the payment turns out to be too small for a held refund, the refund is rejected, but its sender is not told: a stored answer never changes, so it stays `held`. Reconciliation counts these as `rejectedAfterHold`.
- A data folder keeps the database rules it was created with. There are no migrations.
- There is no authentication or signature check, so it must not be exposed to a network.

## Tests

```console
$ ./mvnw test
```

69 tests against the real database, including 24 simultaneous copies of one payment, refunds racing their payments, two service crashes, a restart after `kill -9`, and PostgreSQL itself being killed and restarted. [A failure worth walking through](docs/failure-walkthrough.md) · [60-second demo script](docs/demo-script.md) · MIT license.
