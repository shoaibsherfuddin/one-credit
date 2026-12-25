# Experiment

```console
$ ./one-credit experiment
$ ./one-credit experiment --payments 3000 --wal-sync fsync_writethrough   # macOS only
```

Each takes under a minute. The workload is identical on every run. Timings, and how many accounts the baseline gets wrong, vary.

## Method

**Workload.** `Workload.generate` makes fictional events from a fixed seed. One event in four is delivered two to four times, half of those as neighbours in the queue so that they overlap. The full mix adds refunds (some placed before their payment), refunds larger than the payment, refunds whose payment never happens, reused keys with changed amounts, and replies thrown away after the commit for about 2% of keys.

**Senders.** Each sender delivers over HTTP and waits for the answer before taking the next delivery. After a lost reply or a server error it tries again with a growing random delay. Latency is per delivery and includes retries.

**Reference.** `Workload.expectedBalances` adds up the events, each once. It shares no code with the ledger and never sees the database or the deliveries. A run counts as correct only if every account matches, the number of held refunds matches, and reconciliation finds nothing.

**Reused keys** are sent after everything else. Whichever version of a key arrives first is the one that counts, so sending the changed one first would make it the truth and the reference wrong.

**Baseline.** `CheckThenActLedger` looks up the key, credits, then saves the key, in three transactions. It takes payments only, so that duplicates are the only thing being compared.

**Setup.** MacBook Air (M3, 8 cores, 16 GB), Java 21, PostgreSQL 18 with `fsync`, `synchronous_commit` and `full_page_writes` on, 16 connections. A warm-up run comes first. Sender, service and database share the machine, so these are not capacity figures. They were measured before the trigger on `posting` was added. In a separate run of single inserts it added about 10 µs per journal.

## Default flushing, 10,000 payments

Payments only, one in four delivered more than once. 10000 payments, 14948 deliveries, 200 accounts.
| Handler | Senders | Deliveries/s | p50 ms | p95 ms | p99 ms | Wrong accounts | Cents too many |
| --- | --- | --- | --- | --- | --- | --- | --- |
| check, then act | 1 | 2,752 | 0.4 | 0.6 | 0.9 | 0 | 0 |
| one-credit | 1 | 2,495 | 0.5 | 0.5 | 0.8 | 0 | 0 |
| check, then act | 8 | 7,714 | 1.1 | 1.4 | 2.2 | 200 | 62,056,568 |
| one-credit | 8 | 6,088 | 1.3 | 1.9 | 3.0 | 0 | 0 |
| check, then act | 32 | 7,955 | 3.6 | 7.9 | 13.5 | 200 | 51,027,698 |
| one-credit | 32 | 6,521 | 4.4 | 8.3 | 15.1 | 0 | 0 |

Everything at once: 13602 events, 20680 deliveries, 664 refunds sent before their payment, 89 without one, 211 reused keys, 2% of replies lost.
| Handler | Senders | Deliveries/s | p50 ms | p95 ms | p99 ms | Wrong accounts | Cents too many |
| --- | --- | --- | --- | --- | --- | --- | --- |
| one-credit | 32 | 5,784 | 4.9 | 9.9 | 15.5 | 0 | 0 |

Every payment to the same account.
| Handler | Senders | Deliveries/s | p50 ms | p95 ms | p99 ms | Wrong accounts | Cents too many |
| --- | --- | --- | --- | --- | --- | --- | --- |
| one-credit | 32 | 4,631 | 5.9 | 14.1 | 20.6 | 0 | 0 |

## Full flushing, 3,000 payments

On macOS, PostgreSQL's default does not make the drive write out its own cache, so a power cut could lose commits that were reported as done. `fsync_writethrough` does.

Payments only, one in four delivered more than once. 3000 payments, 4500 deliveries, 200 accounts.
| Handler | Senders | Deliveries/s | p50 ms | p95 ms | p99 ms | Wrong accounts | Cents too many |
| --- | --- | --- | --- | --- | --- | --- | --- |
| check, then act | 1 | 201 | 6.8 | 8.3 | 9.0 | 0 | 0 |
| one-credit | 1 | 302 | 4.0 | 5.9 | 14.2 | 0 | 0 |
| check, then act | 8 | 722 | 12.0 | 18.8 | 24.3 | 177 | 19,494,504 |
| one-credit | 8 | 1,500 | 5.9 | 9.5 | 13.9 | 0 | 0 |
| check, then act | 32 | 1,477 | 19.0 | 42.7 | 69.9 | 178 | 15,423,243 |
| one-credit | 32 | 2,613 | 11.4 | 21.6 | 41.8 | 0 | 0 |

Everything at once: 4053 events, 6214 deliveries, 184 refunds sent before their payment, 26 without one, 77 reused keys, 2% of replies lost.
| Handler | Senders | Deliveries/s | p50 ms | p95 ms | p99 ms | Wrong accounts | Cents too many |
| --- | --- | --- | --- | --- | --- | --- | --- |
| one-credit | 32 | 2,688 | 11.2 | 21.5 | 44.5 | 0 | 0 |

Every payment to the same account.
| Handler | Senders | Deliveries/s | p50 ms | p95 ms | p99 ms | Wrong accounts | Cents too many |
| --- | --- | --- | --- | --- | --- | --- | --- |
| one-credit | 32 | 413 | 61.0 | 177.2 | 261.0 | 0 | 0 |

## Reading it

- The baseline is right with one sender and wrong with eight. The error comes from overlap, not from load.
- "Cents too many" is money credited twice. It is always positive, because a duplicate can only add.
- By default the safe version costs 9 to 21% of throughput. With full flushing it is faster than the baseline, because waiting for the drive dominates and it commits once per payment instead of twice.
- Sending every payment to one account costs 29% of the throughput by default. With full flushing it costs 84%, since each payment holds the balance row until its commit reaches the drive. Accounts that busy would need their balance split over several rows, or computed from postings.
