# 60-second demo

Run `./one-credit crash` once beforehand so that everything is downloaded.

**0:00** "Payment providers send the same notification more than once. The question is whether the customer gets paid more than once."

**0:08** Run `./one-credit crash`. "This starts the service as its own process and sends a payment. The process is killed after the database commits and before it replies."

**0:20** Point at lines 3 to 5. "The money is there, but the sender doesn't know. It delivers again, a new process finds the stored answer, and the balance hasn't moved."

**0:30** Open the table in the README. "This is the obvious way to do it: check, then credit. With one sender it's correct. With eight, all 200 accounts are wrong."

**0:42** Open `PostgresLedger.handle`. "The difference is that the key, the money and the answer are one transaction. A second copy has to wait at the primary key."

**0:52** "This isn't exactly-once delivery. The message can arrive many times. The effect happens once, and only inside this database."
