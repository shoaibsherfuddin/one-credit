# A failure worth walking through

## The handler that passes its test

```java
if (alreadySeen(key)) return;
credit(account, cents);
remember(key);
```

Deliver a payment, deliver it again, check the balance: correct. Now run it with eight senders:

```console
$ ./one-credit experiment
| check, then act | 1 | 2,752 | ... | 0 | 0 |
| check, then act | 8 | 7,714 | ... | 200 | 62,056,568 |
```

Every account is wrong.

## Two ways it fails

**Overlap.** Two copies arrive together. Both look up the key, neither finds it, both credit. A database transaction around the three steps does not fix this at PostgreSQL's default isolation level: each still cannot see the other's uncommitted key. (It would help if saving a key twice were an error that undid the credit. The handler above ignores it.)

**Crash.** The process dies between `credit` and `remember`. The money is there, the key is not, and the sender delivers again because it heard nothing.

Swapping the last two lines trades this for something worse. A crash after `remember` but before `credit` loses the payment, and every retry is told that all is well.

## The fix

Let the database decide who is first, and make the decision part of the same transaction as the money:

```sql
INSERT INTO notification (key, content) VALUES (?, ?) ON CONFLICT DO NOTHING
```

One row inserted means the key is ours. Zero means someone else has it. If another transaction is still working on the same key, PostgreSQL makes this statement wait for it. That wait is what checking first lacks.

`crash` shows the other half. Killed after the commit, the redelivery is answered from the stored row. Killed before it, the key was rolled back together with the money, so the redelivery starts from nothing:

```console
$ ./one-credit crash --at before-commit
...
3. Balance in the database: 0
4. New process 87307. Delivering evt-1 again: {"status":"applied","detail":"credited 1250","replayed":false}
5. Balance in the database: 1250. Problems found: []
```

## A trap in the test setup

The library that runs PostgreSQL here is meant for quick tests, and trades safety for speed by default. With its defaults, `fsync` was off, and both service crash tests still passed: only the service dies, and the database keeps running.

Killing PostgreSQL itself told a different story. A credit that had been acknowledged was gone after the restart. `LocalPostgres` turns the safe settings on, one test asks the running server to confirm them, and another kills the server and checks that the credit is still there. Remove those three settings and both fail.
