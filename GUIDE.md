# Email Delivery System — System Design Learning Guide

*System design mentor guide + a small working Java / PostgreSQL / Docker project.*

**Unique feature of this project: Bounce-Aware Suppression** — "never email a dead or angry address again, even if the message was already waiting in the queue."

> **How to use this guide.** Read Parts 1–11 first (design). Only then read the code (Part 12). Run it (Part 13). Then drill the interview answers (Part 15). If you only have one hour, read Parts 2, 5, 7, 9 and 15.

---

## Verification status — read this first

I believe in telling you exactly what was checked and what was not.

| What | Status | How it was checked |
|---|---|---|
| All 11 main Java files compile (Java 21 compiler, `--release 17`, Jackson 2.16.1) | **Checked** | `javac -Xlint:all`, zero errors |
| HTTP layer: routing, JSON in/out, validation errors, bad JSON, 404/405, "database down → 503" | **Checked by running the server** | `curl` against the real server (the 503 appeared because the JDBC driver was missing in my sandbox, which is exactly what a dead database looks like to the API) |
| Every SQL statement, constraint and index | **Checked in real PostgreSQL 16** | Ran each statement with the same parameter types the JDBC code sends |
| `FOR UPDATE SKIP LOCKED` (two workers get different rows) and the per-address advisory lock (same address waits, different address does not) | **Checked in real PostgreSQL 16** | Two concurrent `psql` sessions; numbers are quoted in Parts 7 and 9 |
| Index effect on the queue query (400,000 rows) | **Measured** | `EXPLAIN (ANALYZE, BUFFERS)`; numbers in Part 7 |
| `SuppressionPolicyTest` (5 tests) | **Run, passed** | Run with a tiny stand-in for JUnit |
| `EmailIntegrationTest` (11 tests) | **Compiles; NOT run** | Needs the JDBC driver |
| Java + PostgreSQL working together end to end (the sample JSON for database-backed calls in Part 13) | **NOT run — derived from the code** | My sandbox could not download the PostgreSQL JDBC driver (Maven Central was blocked) |
| `mvn package`, `docker build`, `docker compose up` | **NOT run** | No Maven Central access and no Docker daemon in my sandbox |

**What this means for you.** The design, the SQL and the HTTP layer are verified. The first `docker compose up --build` on your machine is the first time the Java code and PostgreSQL talk to each other. Part 13 has a first-run checklist and, as a stronger check, an optional command that runs the 11 integration tests against your Compose database. If anything fails, send me the error text. Treat the sample responses for database-backed calls as "what the code is designed to return," not as copied output.

---

# PART 1 — Understand the title and set the scope

## 1.1 What is an "Email Delivery System"?

An email delivery system is a service that other programs use to send email *for them*. Real examples are SendGrid, Amazon SES, Mailgun and Postmark.

Think of the post office. You do not drive each letter to each house. You hand the letters to the post office, and it handles sorting, trucks, failed deliveries and returned mail. An email delivery system is that post office for email.

**Who uses it**

- **Developers and their applications** (the "client"). A shop's backend calls our API: "send this receipt to ann@example.com."
- **End recipients** (Ann). They never see our system, but our mistakes land in their inbox, or fail to.
- **Operators and support staff.** They ask: "Why didn't Ann get her password reset?"

**The main problem it solves**

Sending *one* email from your laptop is easy. Sending *millions*, reliably, is hard, because:

1. **Receiving mail servers are slow, busy and sometimes down.** A send can fail for reasons that go away in five minutes.
2. **Some failures never go away.** The mailbox was deleted. Sending again is pointless.
3. **You cannot unsend.** An email that leaves is gone. A duplicate is visible to the customer. A lost password-reset email makes someone angry.
4. **Reputation is shared.** Gmail and Outlook judge a sender by how much of its mail bounces or gets reported as spam. If we keep mailing dead addresses, providers start putting *all* our customers' mail in spam. For example, Google asks bulk senders to keep the reported-spam rate under 0.1% and never reach 0.3% ([Google's sender guidelines FAQ](https://support.google.com/a/answer/14229414)). Check the current numbers before you quote them in an interview.
5. **"Accepted" is not "delivered."** Gmail may accept a message and then bounce it later, asynchronously.

## 1.2 A realistic user story, start to finish

ShopEasy is a customer of our platform. Ann buys a book.

1. ShopEasy's backend calls `POST /messages` with `to: ann@example.com`, subject "Your receipt".
2. We validate, **save the message and one delivery row in PostgreSQL**, and answer **202 Accepted** with a message id. We have *not* sent anything yet.
3. A background worker picks the delivery up, asks the mail server to deliver it, and marks it `SENT`.
4. ShopEasy calls `GET /messages/{id}` and sees `SENT`.

Now the part that makes this title interesting:

5. Three months later Ann's old address `ann@example.com` is closed. ShopEasy sends a promo. The receiving server answers "550 no such mailbox" — a **hard bounce**.
6. We record that bounce. From now on `ann@example.com` is **suppressed**: if *any* customer sends to it, we skip it and show `SUPPRESSED` in the status instead of sending.
7. Two minutes later another customer queues a large campaign that includes Ann's address. The campaign waits in the queue for 40 minutes. A bounce arrives *during* the wait. **Our worker checks the suppression list again right before sending**, so Ann's address is still skipped.

Step 7 is the heart of the project.

## 1.3 The most important operations

| # | Operation | Why it matters |
|---|---|---|
| 1 | Accept a send request (validate, store, answer fast) | The core flow |
| 2 | Deliver in the background with retries | Receiving servers fail temporarily |
| 3 | Show delivery status per recipient | Customers and support need answers |
| 4 | Record a bounce or spam complaint | Input to the reputation rule |
| 5 | Decide who is suppressed, and enforce it | **The unique feature** |

## 1.4 What makes it interesting for a backend engineer

- **It is asynchronous.** The API answers before the work is done. Everything about status, retries and "what if we crash halfway" follows from that.
- **The side effect is irreversible.** You must choose between "might lose an email" and "might send twice." Most email systems choose *at-least-once* (duplicates are possible, loss is not). Part 9 explains why.
- **A slow, unreliable outside dependency** sits in the middle of every request.
- **A rule depends on information that arrives later** (bounces). Checking only at accept time is not enough.
- **Traffic is bursty.** A marketing campaign can be millions of emails at once.

## 1.5 Two scopes

### A. Interview-scale design (what you would *talk about*)

A large platform would have: API gateway with authentication and rate limits, a send service, a durable message queue, a fleet of workers with **per-recipient-domain throttling**, a pool of mail servers (MTAs) with warmed-up IP addresses, SPF/DKIM/DMARC signing, a bounce and complaint intake, a suppression service, event streaming for analytics, customer webhooks, templates, and data retention jobs.

Everything in this list is **a future design option** unless Part 12 shows it in code.

### B. The working learning project (what you can *run*)

| Included in the code | Not in the code (discussed only) |
|---|---|
| Java HTTP API (JDK `HttpServer`) | Authentication, API keys, per-customer quotas |
| PostgreSQL schema: `messages`, `deliveries`, `bounce_events`, `suppressions` | Message broker (Kafka, SQS, RabbitMQ) |
| A queue built on the `deliveries` table | Cache (Redis) |
| Background workers (2 threads) with retry and backoff | Many app servers, load balancer |
| A **simulated** mail server (no real email is ever sent) | Real SMTP, DKIM/SPF/DMARC |
| **Bounce-aware suppression** (the unique feature) | Per-domain throttling, IP warm-up |
| Unit and integration tests | Templates, attachments, open/click tracking, unsubscribe links |

## 1.6 Assumptions (stated, not hidden)

1. One tenant. There is no login; the API listens on localhost only.
2. `from` is accepted as given. We do not verify that the sender owns the domain.
3. Addresses are compared **case-insensitively** (`Bob@X.com` equals `bob@x.com`).
4. A message has 1–50 recipients, a subject up to 200 characters and a body up to 100,000 characters.
5. "Sending" is simulated by recipient domain: `hardbounce.test` → permanent failure, `softbounce.test` → temporary failure, anything else → accepted.
6. Bounce and complaint reports reach us through a webhook, and the provider **may send the same event more than once**.
7. At-least-once delivery is acceptable: a rare duplicate email is better than a lost one.

---

# PART 2 — Select one title-specific unique feature

## 2.1 Three candidates

| | **A. Idempotent send** (`Idempotency-Key`) | **B. Per-domain throttling** | **C. Bounce-aware suppression** |
|---|---|---|---|
| **What it is** | Same key twice → one email | Never send more than N/second to one provider | Never mail an address that hard-bounced or complained; give soft bounces a limit |
| **Fit for email** | Good, but the same idea appears in payments, bookings and orders | Very good (real providers do this) | **Excellent. Every email provider has it; it is about the nature of email** |
| **Real product value** | High (client retries) | High at large scale; irrelevant at small scale | **High at every scale: protects sender reputation and customers' deliverability** |
| **Engineering concept** | Idempotency, unique constraints | Rate limiting, token bucket, fairness | **Data integrity, race conditions between "check" and "act," idempotent webhooks, per-key locking** |
| **Difficulty with Java + PostgreSQL only** | Low | High: depends on time, hard to show the same result twice, and simulating provider behaviour is awkward | **Medium, and fully repeatable in a demo** |

## 2.2 Decision: **C — Bounce-Aware Suppression**

**Why C wins.** It is the only candidate that is *specific to email*, it matters even for a tiny system, and it teaches three things interviewers love: handling duplicate webhooks, racing "check" against "act", and locking by a business key.

**Why not A.** It is a good feature, but it is the stock answer for every title with a "create" button. I will *discuss* its absence honestly in Part 9 (duplicate requests), and it is a natural "what to build next."

**Why not B.** At small scale it is not needed, and without real time and real providers it is hard to demonstrate and to verify.

I do **not** implement A or B.

## 2.3 The feature in detail

**1. Name.** Bounce-Aware Suppression ("never email a dead address twice").

**2. The exact problem.** If we keep sending to addresses that bounce or complain, mailbox providers lower our reputation, and then legitimate mail from *every* customer lands in spam. We need to learn from bounces and stop mailing those addresses — and the rule must hold even for mail that is already waiting in the queue.

**3. Before and after.**

*Before:* ShopEasy sends 10,000 promos. 400 addresses are dead. The next month, ShopEasy sends again. The same 400 bounce again. After a few rounds the provider throttles us and receipts start going to spam.

*After:* The first bounce for each dead address is recorded. The next send shows those 400 recipients as `SUPPRESSED` in the response, and **no mail is attempted**. The bounce rate falls and reputation recovers.

**4. Functional requirements and behaviour.**

| Event | Rule |
|---|---|
| `HARD_BOUNCE` (mailbox does not exist) | Suppress immediately, permanently |
| `COMPLAINT` (recipient marked spam) | Suppress immediately, permanently |
| `SOFT_BOUNCE` (mailbox full, server busy) | Suppress when there are **3 soft bounces in 7 days** (reason `SOFT_BOUNCE_LIMIT`) |
| Sending to a suppressed address | Accepted request, recipient shown as `SUPPRESSED`, **no email attempted** |
| Same event reported twice | Second report changes nothing (`duplicate: true`) |
| Message queued earlier, then bounce arrives | Worker re-checks before sending and marks it `SUPPRESSED` |
| Delivery ends in permanent failure | The worker itself records a hard bounce (so the system learns without any webhook) |
| Delivery gives up after 4 temporary failures | The worker records one soft bounce |

**5. Edge cases.**

- `Bob@X.com` vs `bob@x.com` (a capital letter must not sneak past the list).
- Same address twice in one request.
- The provider re-sends the same webhook event.
- Two soft-bounce reports for the same address at the same instant.
- A bounce arrives *after* we queued the message but *before* we send it.
- A bounce arrives *while* we are sending (cannot be fully prevented; see Part 10).
- Address is already suppressed and then bounces again (keep the original reason).

**6. Data it stores.** `bounce_events` (every report, the audit log and the duplicate filter) and `suppressions` (one row per blocked address). Full schema in Part 7.

**7. API operations.** `POST /webhooks/bounces` (record an event), `GET /suppressions/{email}` (check an address). The enforcement is inside `POST /messages` and the worker.

**8. Request path through the code.**
`Api` → `EmailService.recordBounce` → `EmailRepository` (lock address → insert event → count soft bounces) → `SuppressionPolicy.decide` → insert into `suppressions` → response.
Enforcement: `EmailService.send` (checkpoint 1) and `DeliveryWorker.processOne` (checkpoint 2).

**9. What could fail or give wrong results.**

1. A bounce is processed twice → soft-bounce count too high → address suppressed too early.
2. Two soft bounces counted at the same time → both see "2", nobody sees "3" → address never suppressed.
3. We check suppression only when accepting → mail queued 40 minutes ago is still sent.
4. A capital letter in the address bypasses the list.
5. Half-saved state: delivery marked failed but bounce not recorded.

**10. How the design handles those cases.**

| Failure | Mechanism |
|---|---|
| 1 | `event_id` is the primary key; `INSERT … ON CONFLICT DO NOTHING`; the policy only runs when the insert really inserted a row |
| 2 | `pg_advisory_xact_lock` keyed by the address: reports for the same address run one after another |
| 3 | **Second checkpoint** inside the worker's transaction, right before sending |
| 4 | Normalize (trim, lower-case) in Java; `CHECK (email = lower(email))` in SQL |
| 5 | One transaction: `markFailed` + `recordBounce` commit together |

**11. Trade-offs and limitations.**

- A bounce that arrives *during* the few milliseconds of an in-flight send cannot stop that send.
- Suppression is permanent in this project. There is no "remove from list" endpoint (real products need one for fixing mistakes; see Part 14).
- The soft-bounce window counts events in the last 7 days. It does not reset after a successful delivery.
- The suppression list is global, not per customer. In real products it is usually per customer for complaints and global for hard bounces; that is a policy choice (Part 10).
- The check happens inside the delivery transaction, so rows stay locked while sending (Part 10 shows when this stops being acceptable).

**12. What you learn.** How to enforce a rule that depends on *late-arriving information*; how to make a webhook handler safe against duplicates; how to use a database lock keyed by a business value; how to keep two related writes atomic.

**13. How to describe it honestly on a resume and in an interview.**

> *Resume line:* "Built a bounce-aware suppression system for an email delivery service in Java and PostgreSQL: idempotent bounce webhook (event-id primary key), per-address advisory locking for concurrent soft-bounce counting, and a second suppression check at dispatch time for already-queued mail."
>
> *Interview, one sentence:* "In my learning project I implemented the suppression list that email providers use to protect sender reputation. The interesting part is that checking at accept time is not enough, because mail can wait in the queue, so the worker checks again just before sending."
>
> **Do not say** it handles production email, real SMTP, or millions of messages. It is a small demonstration with a *simulated* mail server.

## 2.4 Feature traceability checklist (plan — filled again in Part 14)

| Requirement | Architecture | API | Database | Java files | Runnable demo | Interview questions |
|---|---|---|---|---|---|---|
| Suppress hard bounce / complaint at once | `EmailService` owns the rule, `SuppressionPolicy` decides | `POST /webhooks/bounces` | `bounce_events`, `suppressions` | `EmailService`, `SuppressionPolicy`, `EmailRepository` | Part 13 steps 5, 6 | U1, U3, U6 |
| 3 soft bounces in 7 days → suppress | same | same | `bounce_events_email_time_idx` | same + `countRecentSoftBounces` | Part 13 step 8 | U4 |
| Block at accept time (checkpoint 1) | `EmailService.send` | `POST /messages` → recipient `SUPPRESSED` | `findSuppressions` (`ANY`) | `EmailService.send` | Part 13 step 6 | U2 |
| Block at dispatch time (checkpoint 2) | `DeliveryWorker.processOne` | `GET /messages/{id}` shows `SUPPRESSED` | `suppressions` PK lookup | `DeliveryWorker` | Part 13 step 7 | U2, U7 |
| Duplicate event is harmless | webhook handler | `POST /webhooks/bounces` → `duplicate:true` | `bounce_events.event_id` PK | `insertBounceEvent` | Part 13 step 9 | U5 |
| Concurrent reports counted right | per-address lock | same | `pg_advisory_xact_lock` | `lockAddress` | `EmailIntegrationTest` | U6 |
| Worker learns from its own failures | worker calls the same rule | `GET /suppressions/{email}` | same tables | `DeliveryWorker` | Part 13 step 10 | U8 |

---

# PART 3 — Requirements and design goals

## 3.1 Functional requirements (priority order)

1. **Accept a send request** (1–50 recipients), validate it, store it durably, and respond quickly with `202`.
2. **Deliver in the background**, one delivery per recipient, with retries and exponential backoff for temporary failures.
3. **Report status** per recipient: `QUEUED`, `SENT`, `FAILED` or `SUPPRESSED`.
4. **Bounce-aware suppression (the unique feature):** record bounce/complaint events idempotently, apply the suppression rule, enforce it when accepting *and* when dispatching.
5. **Let anyone check** whether an address is suppressed, and why.

Optional knob used in demos: `sendAfterSeconds` delays the first attempt (like "schedule for later").

## 3.2 Non-functional requirements (only the ones that matter here)

| Requirement | Why it matters for *this* system | How we would recognise success |
|---|---|---|
| **Correctness: never send to a suppressed address** | The reason the feature exists | Integration test: a message queued before a bounce is `SUPPRESSED` and the transport was never called |
| **Durability: accepted means saved** | If we answer 202 and then lose the message, the customer will never know | The `202` is returned only after `COMMIT`; kill the app and the rows remain |
| **No double processing by workers** | Two workers sending the same delivery means two emails | 30 deliveries, 4 concurrent workers → exactly 30 sends, no repeats (integration test) |
| **At-least-once, not at-most-once** | Losing a password-reset email is worse than a duplicate receipt | A crash before `COMMIT` leaves the row `QUEUED` (Part 9) |
| **Fast accept** | Clients call us inside their own request handlers | Target for the real system: p95 under about 100 ms at peak. The project has no load test, so this is a *goal*, not a measurement |
| **Concurrency** | Bursts and webhook retries are normal | Concurrent soft bounces still suppress at the 3rd (integration test) |
| **Reliability under failure** | Mail servers and databases do fail | DB down → API answers 503, worker keeps retrying every 2 s, nothing is lost |
| **Security** | Email is a phishing tool | *In the project:* localhost-only port, no secrets in responses, safe error messages. *Future:* API keys, webhook signatures, sender-domain verification |
| **Maintainability** | You must be able to read it | 11 small files, one responsibility each |
| **Growth** | Bodies and delivery rows pile up (Part 4) | Retention and partitioning are discussed in Part 11 |

**Left out on purpose:** "99.999% availability," "global multi-region," "exactly-once delivery." They are common in system design answers but cannot be demonstrated or justified at this scale. Exactly-once is not achievable for email, as Part 9 explains.

## 3.3 The two hardest design challenges

- **For the title:** *Doing an irreversible action (sending) reliably through a slow, unreliable outside system — and choosing between possible loss and possible duplicates.*
- **For the unique feature:** *Making a rule correct when the information it needs (a bounce) arrives later than the work it should block (a queued message), and when many events for the same address arrive at the same time.*


---

# PART 4 — Capacity estimation

> **These are example assumptions for learning, not measurements.** Nobody asked me to size a real company. The goal is to practise the *method*: assume, calculate, then let the numbers change the design.

## 4.1 Assumptions

| Assumption | Value |
|---|---|
| Emails (deliveries) per day | **10,000,000** |
| Recipients per send request (average) | 2.5 |
| So send API calls per day | 10,000,000 ÷ 2.5 = **4,000,000** |
| Peak traffic compared with average | **10×** (campaigns and "9 a.m. Monday" bursts) |
| Time to hand one email to a receiving server | **0.2 seconds** |
| Bounces and complaints reported | **3%** of deliveries |
| Average body size | **20 KB** of HTML |
| Compression of body text stored by PostgreSQL | about 4× (an *assumption*; measure it) |
| One `deliveries` row including its indexes | about 200 bytes |
| One `bounce_events` row | about 150 bytes |

## 4.2 Calculations and what they mean

| Quantity | Calculation | Result | Meaning in plain words |
|---|---|---|---|
| Send API calls, average | 4,000,000 ÷ 86,400 s | **≈ 46 per second** | One small server can do this |
| Send API calls, peak | 46 × 10 | **≈ 460 per second** | Still small for PostgreSQL inserts |
| Deliveries, average | 10,000,000 ÷ 86,400 | **≈ 116 per second** | The work the workers must keep up with |
| Deliveries, peak | 116 × 10 | **≈ 1,160 per second** | Burst workers must handle |
| Bounce events, average | 3% × 10,000,000 = 300,000 per day | **≈ 3.5 per second** (peak ≈ 35) | Webhook traffic is tiny |
| Suppression lookups | 2 per delivery (accept + dispatch) | **≈ 230 per second** average, **≈ 2,300** peak | Primary-key lookups; trivial for PostgreSQL |
| `deliveries` storage | 10,000,000 × 200 B | **≈ 2 GB per day**, 60 GB per month | Fine for one database for a while |
| `bounce_events` storage | 300,000 × 150 B | **≈ 45 MB per day**, 16 GB per year | Negligible |
| Message body storage | 4,000,000 × 20 KB = 80 GB raw; ÷ 4 | **≈ 20 GB per day**, 600 GB per 30 days | **This is the big one** |
| Suppression list size | say 50 million addresses × 150 B | **≈ 7.5 GB** | Fits in memory on a normal database server |
| Sends in flight at the same moment | rate × time (Little's law) = 1,160 × 0.2 s | **≈ 230 at peak** (≈ 23 average) | See below |
| Time to drain one big campaign | 5,000,000 ÷ 1,160 per second = 4,321 s | **≈ 72 minutes** | See below |

*Little's law in one line:* the number of things in progress = arrival rate × time each one takes.

## 4.3 What the numbers change in the design

1. **The body is the storage problem, not the delivery rows.** So: keep bodies for a short time (for example 30 days), keep the small delivery rows longer, and later store *templates + variables* instead of full HTML per message. In the project the body lives in `messages.body`, and it is stored once per message, **not once per recipient**.
2. **A 72-minute drain makes the second suppression check mandatory.** A promotional campaign can sit in the queue for over an hour. Bounces will arrive during that hour. Checking only at accept time would send mail to addresses we learned are dead. *This single calculation justifies the unique feature's "checkpoint 2."*
3. **230 sends in flight is a warning.** In the *project*, a worker keeps a database transaction open while it talks to the mail server (Part 8). That means roughly 230 open database connections at peak. PostgreSQL can technically hold hundreds, but it is wasteful and fragile. This is the **first redesign trigger** (Part 11).
4. **Suppression lookups are cheap**, so doing them twice per delivery costs almost nothing. No cache is needed yet.
5. **API write rate (460/s) is low**, so one PostgreSQL primary is enough for the accept path. We do not need sharding or a message broker *for throughput* at this size.

The calculation that did **not** change a decision is the bounce-event volume (45 MB/day). I keep it only to show it is small.

## 4.4 What I actually measured in PostgreSQL (my sandbox, PostgreSQL 16)

| Measurement | Result |
|---|---|
| 400,040 `deliveries` rows (40 queued) | table size 42 MB, about 105 bytes per row (short strings, no `detail`) |
| Queue query **with** the partial index | **6 buffers read, 0.05 ms** |
| Same question **without** the index | **5,335 buffers read, 31 ms** (it scanned all 400,000 rows) |
| Size of the partial index `deliveries_due_idx` | **16 kB** (it only contains `QUEUED` rows) |
| Soft-bounce count for one address among 100,000 events | **0.04 ms**, uses `bounce_events_email_time_idx` |

My 200 bytes per row assumption is higher than the 105 I measured because real rows have longer addresses and `detail` text, and indexes add more. Measure your own data before trusting either number.

---

# PART 5 — High-level system design

## 5.1 Architecture of the **working project**

```
   Client (curl / PowerShell)                 Mail provider (simulated by you with curl)
        |                                                   |
        |  POST /messages   GET /messages/{id}              |  POST /webhooks/bounces
        |  GET /suppressions/{email}   GET /health          |
        v                                                   v
 +--------------------------- Java app (one container) -----------------------------+
 |                                                                                   |
 |   Api  --  HTTP routes, JSON in/out, turns errors into JSON                       |
 |    |                                                                              |
 |    v                                                                              |
 |   EmailService  --  validation, "accept a message", "record a bounce"             |
 |    |      \                                                                       |
 |    |       SuppressionPolicy  --  pure rule: hard/complaint = 1 strike,           |
 |    |                              soft = 3 strikes in 7 days                      |
 |    v                                                                              |
 |   EmailRepository  --  ALL SQL lives here                                         |
 |    ^                                                                              |
 |    |        DeliveryWorker x 2 threads  --  claim a due row, RE-CHECK suppression,  |
 |    +------- send, then mark SENT / FAILED / retry / SUPPRESSED                      |
 |                     |                                                             |
 |                     v                                                             |
 |               MailTransport (interface) --> SimulatedTransport (fake mail server)  |
 +----------------------------------|------------------------------------------------+
                                    v
                    PostgreSQL (separate container)
          messages | deliveries (the queue) | bounce_events | suppressions
```

## 5.2 Components and ownership

| Component | Job | Rules it owns |
|---|---|---|
| `Api` | HTTP only: pick route, parse JSON, write JSON | Status codes, max body size |
| `EmailService` | Business logic and transactions | Input validation, address normalization, **"suppressed recipients are not queued"**, **"apply the suppression rule when an event arrives"** |
| `SuppressionPolicy` | The pure rule | **hard = 1, complaint = 1, soft = 3 in 7 days** |
| `EmailRepository` | All SQL | Row locking (`SKIP LOCKED`), duplicate-safe inserts |
| `DeliveryWorker` | Background sending | **Second suppression check**, retry and backoff, give-up limit (4 attempts) |
| `MailTransport` / `SimulatedTransport` | Talk to the outside world | Which outcome each domain gets |
| PostgreSQL | Durable truth | Primary/foreign keys, `UNIQUE`, `CHECK`, indexes |

**Why this structure?** Each layer has one reason to change. If the suppression rule changes (say 5 soft bounces), only `SuppressionPolicy` changes. If we switch the mail server, only `MailTransport` changes. If we move to a different database, only `EmailRepository` changes.

**Why a table as the queue?** The accept step must save the message *and* the "please send this" instruction atomically. If the queue were a separate system, a crash between the two writes would lose mail or send mail we do not remember. With one table, both are one transaction. The price: PostgreSQL is not built for millions of queue operations per second (Part 11).

## 5.3 One normal request, step by step

`POST /messages` to `ann@example.com`:

1. `Api` reads the JSON body (max 512 KB) into a `SendRequest`.
2. `EmailService.send` validates, lower-cases addresses and removes duplicates.
3. One transaction: insert into `messages`; look up suppressions for all recipients with **one query**; insert one `deliveries` row per recipient (`QUEUED`).
4. `COMMIT`. `Api` answers **202** with the message id and `Location: /messages/{id}`.
5. Later, a worker claims the row, calls the transport, sets `SENT`.

## 5.4 One request using the unique feature

`POST /webhooks/bounces` with `HARD_BOUNCE` for `gone@example.com`:

1. `Api` parses the body.
2. `EmailService.recordBounce` validates, then opens a transaction.
3. **Lock the address** (`pg_advisory_xact_lock`).
4. Insert the event (`ON CONFLICT DO NOTHING`). It is new, so the rule runs.
5. `SuppressionPolicy.decide(HARD_BOUNCE, …)` → suppress.
6. Insert into `suppressions`. `COMMIT` (lock is released).
7. Response: `{"duplicate":false,"suppressed":true,"suppressionReason":"HARD_BOUNCE",…}`.

From this moment, `POST /messages` to that address shows `SUPPRESSED`, and a worker holding an older queued delivery to that address will skip it.

## 5.5 FUTURE design (not in the code): interview-scale architecture

```
 Customer apps
      |
 Load balancer --> API servers (auth, rate limits, validation)
                        |
                        v
               Durable queue / log (Kafka, SQS...)         [FUTURE]
                        |
                        v
        Worker fleet, partitioned by recipient domain       [FUTURE]
        (per-domain throttles: one lane for gmail.com,
         one for outlook.com ...)
                        |
                        v
        Mail servers (MTAs) with warmed-up IP pools,       [FUTURE]
        DKIM signing, SPF/DMARC alignment
                        |
                        v
                 Receiving providers (Gmail, Outlook...)
                        |  bounces, complaints, delivery receipts
                        v
        Bounce/complaint intake --> Suppression service     [FUTURE]
        (primary store + in-memory cache such as Redis)
                        |
        Event stream --> analytics, customer webhooks       [FUTURE]
```

In this future design the suppression list moves into a dedicated service with a cache, and the check at dispatch time becomes a very fast lookup. The *idea* stays the same: **check when accepting, and again right before sending.**

---

# PART 6 — API design

All bodies are JSON. All errors look like `{"code":"…","message":"…"}`. The server **never** shows SQL text or stack traces.

## 6.1 `POST /messages` — send an email (core flow)

- **Purpose:** accept one email for 1–50 recipients.
- **Request fields**

| Field | Required | Rule |
|---|---|---|
| `from` | yes | valid address, ≤ 254 chars |
| `to` | yes | 1–50 addresses; duplicates (any capitalization) are merged |
| `subject` | yes | 1–200 chars |
| `body` | yes | 1–100,000 chars, not blank |
| `sendAfterSeconds` | no | 0–3600, delays the first attempt (default 0) |

- **Success: `202 Accepted`** with header `Location: /messages/{id}`

```json
{
  "messageId": "b6d5f6e2-3c1a-4a8e-9d0f-2f5d3b9c7a11",
  "status": "ACCEPTED",
  "recipients": [
    {"recipient": "ann@example.com",  "status": "QUEUED",     "detail": null},
    {"recipient": "gone@example.com", "status": "SUPPRESSED", "detail": "suppressed: HARD_BOUNCE"}
  ]
}
```

- **Errors**

| Status | `code` | When |
|---|---|---|
| 400 | `VALIDATION_FAILED` | Any field rule broken. All problems are listed in one message, separated by `;` |
| 400 | `INVALID_JSON` | Not JSON, wrong types, or an **unknown field** (a typo like `sendAfterSecond` is an error on purpose) |
| 400 | `EMPTY_BODY` | No body |
| 413 | `BODY_TOO_LARGE` | Over 512 KB |
| 503 | `DATABASE_UNAVAILABLE` | Database not reachable |

- **Idempotent? No.** Calling it twice **creates two messages and sends two emails**. That matters because a client that times out and retries will duplicate the email. The fix in real systems is an `Idempotency-Key` header (stored with a unique constraint). **It is not implemented here**; it is the best "next feature" (Part 14).
- **Why 202 and not 200 or 201?** 202 means "I accepted this and will process it later." Nothing has been sent yet.

## 6.2 `GET /messages/{id}` — see delivery status

- **Success: `200`**

```json
{
  "id": "b6d5f6e2-3c1a-4a8e-9d0f-2f5d3b9c7a11",
  "from": "shop@example.com",
  "subject": "Your receipt",
  "createdAt": "2026-12-13T08:30:00.123456Z",
  "deliveries": [
    {"id": 1, "recipient": "ann@example.com", "status": "SENT", "attempts": 1,
     "detail": "250 accepted", "nextAttemptAt": "2026-12-13T08:30:00.123456Z",
     "sentAt": "2026-12-13T08:30:01.4Z"}
  ]
}
```

- **Errors:** `400 INVALID_ID` (not a UUID), `404 MESSAGE_NOT_FOUND`.
- **Idempotent? Yes** (read-only). Safe to poll.
- **Status meanings:** `QUEUED` = waiting or being retried (`attempts` tells you how many tries), `SENT` = the mail server accepted it, `FAILED` = gave up (permanent failure, or 4 temporary failures), `SUPPRESSED` = we deliberately did not send.
- **`SENT` does not mean "reached the inbox."** It means the receiving server accepted it. A bounce can still arrive later through the webhook.

## 6.3 `POST /webhooks/bounces` — report a bounce or complaint (unique feature)

- **Purpose:** the mail provider (or you, with `curl`) tells us about a bounce or complaint.
- **Request fields**

| Field | Required | Rule |
|---|---|---|
| `eventId` | yes | 1–100 chars, **unique per real-world event** (the provider's own id) |
| `type` | yes | `HARD_BOUNCE`, `SOFT_BOUNCE` or `COMPLAINT` |
| `email` | yes | valid address (stored lower-case) |
| `detail` | no | ≤ 500 chars, free text such as the SMTP reply |

- **Success: `200`**

```json
{"eventId":"evt-1001","duplicate":false,"suppressed":true,"suppressionReason":"HARD_BOUNCE","softBouncesInWindow":0}
```

`softBouncesInWindow` counts soft-bounce events for that address in the last 7 days, including this one.

- **Errors:** `400 VALIDATION_FAILED`, `400 INVALID_JSON`, `503 DATABASE_UNAVAILABLE`.
- **Idempotent? Yes, by design.** Webhook senders retry when they do not get a fast answer. Sending the same `eventId` again returns `"duplicate":true` and **changes nothing**. If this endpoint were not idempotent, one soft bounce delivered three times would suppress a healthy address.

## 6.4 `GET /suppressions/{email}` — is this address blocked?

- **Success: `200`**

```json
{"email":"gone@example.com","reason":"HARD_BOUNCE","causedByEventId":"evt-1001","createdAt":"2026-12-13T08:31:10.5Z"}
```

- **Errors:** `404 NOT_SUPPRESSED` (this is the normal "healthy address" answer), `400 VALIDATION_FAILED`.
- **Idempotent? Yes** (read-only). The email may be URL-encoded (`%40`) or plain `@`.

## 6.5 `GET /health`

`200 {"status":"ok"}` when the app can run `SELECT 1`; `503 DATABASE_UNAVAILABLE` otherwise. It exists so that Part 13 can check that the app *and* the database work with one command.

## 6.6 How the APIs support the user story

| Story step | API |
|---|---|
| Shop sends Ann a receipt | `POST /messages` |
| Shop checks the result | `GET /messages/{id}` |
| Ann's address bounces | `POST /webhooks/bounces` |
| Next promo skips Ann | `POST /messages` → recipient `SUPPRESSED` |
| Support asks "why was Ann skipped?" | `GET /suppressions/ann@example.com` |


---

# PART 7 — Database and data model

The full file is `db/schema.sql` (shown in Part 12). Here is the reasoning.

## 7.1 Tables and why each exists

| Table | Purpose | Why it must exist |
|---|---|---|
| `messages` | One row per accepted email (sender, subject, body) | The body is stored **once**, even with 50 recipients |
| `deliveries` | One row per (message, recipient). **This is also the queue.** | One recipient can bounce while another succeeds, so each needs its own status, attempt count and next-attempt time |
| `bounce_events` | Every bounce/complaint ever reported | It is the audit trail, the duplicate filter (`event_id` is the primary key) and the source for counting soft bounces |
| `suppressions` | One row per blocked address | **The unique feature's decision.** "Is this address blocked?" becomes a primary-key lookup |

I did **not** add a customers table, a templates table, a counter table for soft bounces, or a table of attempts. Soft bounces are counted from `bounce_events`, so there is no second copy of the truth to keep in sync.

## 7.2 ER diagram

```mermaid
erDiagram
    messages ||--o{ deliveries : "one row per recipient"
    bounce_events ||--o| suppressions : "caused_by_event_id"

    messages {
        uuid id PK
        text sender
        text subject
        text body
        timestamptz created_at
    }
    deliveries {
        bigint id PK
        uuid message_id FK
        text recipient
        text status
        int attempts
        timestamptz next_attempt_at
        text detail
        timestamptz sent_at
        timestamptz updated_at
    }
    bounce_events {
        text event_id PK
        text email
        text type
        text detail
        timestamptz received_at
    }
    suppressions {
        text email PK
        text reason
        text caused_by_event_id FK
        timestamptz created_at
    }
```

`deliveries.recipient` and `suppressions.email` are joined **by value, on purpose, with no foreign key**. A suppression must be able to exist for an address that has never been in a delivery (for example a complaint reported by the provider about something we do not remember).

## 7.3 Example rows

`messages`

| id | sender | subject | created_at |
|---|---|---|---|
| b6d5f6e2-… | shop@example.com | Your receipt | 2026-12-13 08:30:00+00 |

`deliveries`

| id | message_id | recipient | status | attempts | next_attempt_at | detail |
|---|---|---|---|---|---|---|
| 1 | b6d5f6e2-… | ann@example.com | SENT | 1 | 08:30:00 | 250 accepted |
| 2 | b6d5f6e2-… | gone@example.com | SUPPRESSED | 0 | 08:30:00 | suppressed: HARD_BOUNCE |
| 3 | b6d5f6e2-… | busy@softbounce.test | QUEUED | 2 | 08:30:06 | 452 4.2.2 mailbox is full |

`bounce_events`

| event_id | email | type | received_at |
|---|---|---|---|
| evt-1001 | gone@example.com | HARD_BOUNCE | 2026-12-13 08:31:10 |
| delivery-3-gave-up | busy@softbounce.test | SOFT_BOUNCE | 2026-12-13 08:30:14 |

`suppressions`

| email | reason | caused_by_event_id |
|---|---|---|
| gone@example.com | HARD_BOUNCE | evt-1001 |

## 7.4 Constraints and what each one protects

| Constraint | Protects against | I checked it in PostgreSQL |
|---|---|---|
| `deliveries UNIQUE (message_id, recipient)` | Same address twice in one message → two emails | Yes: `duplicate key value violates unique constraint "deliveries_message_id_recipient_key"` |
| `CHECK (recipient = lower(recipient))` (also on `bounce_events.email`, `suppressions.email`) | `Bob@X.com` bypassing the lower-case suppression lookup | Yes: `violates check constraint "deliveries_recipient_check"` |
| `suppressions.caused_by_event_id → bounce_events` (FK) | A suppression with no explanation | Yes: `violates foreign key constraint` |
| `bounce_events.event_id` PRIMARY KEY | The same event counted twice | Yes (replay inserted 0 rows) |
| `suppressions.email` PRIMARY KEY | Two suppression rows for one address | `ON CONFLICT DO NOTHING` |
| `status`, `type`, `reason` `CHECK … IN (…)` | Typos like `'SNET'` | By definition |
| length checks on subject, body, sender | Giant payloads, empty mails | By definition |

## 7.5 Indexes — and why only two extra ones

| Index | Query it serves | Why it helps |
|---|---|---|
| `deliveries_due_idx ON deliveries (next_attempt_at, id) WHERE status = 'QUEUED'` (**partial**) | The worker's question: "oldest due QUEUED row" | Only queued rows are in it, so it stays tiny while millions of finished rows pile up. **Measured at 400,040 rows: 6 buffers / 0.05 ms with it, 5,335 buffers / 31 ms without it.** Index size 16 kB |
| `bounce_events_email_time_idx ON bounce_events (email, received_at)` | "Soft bounces for this address in the last 7 days" | Jumps to one address, then reads a small time range. Measured 0.04 ms among 100,000 events |

No other index is needed:

- `deliveries (message_id, recipient)` is already indexed by the `UNIQUE` constraint, which also serves `GET /messages/{id}` (it looks up by `message_id`, the leading column).
- `suppressions` and `bounce_events` are looked up by their primary keys.
- I did **not** index `deliveries.recipient` or `status` alone: nothing in the project queries by them.

## 7.6 The important SQL, in simple words

**A. Claim one due delivery (the queue)**

```sql
SELECT d.id, d.recipient, d.attempts, m.sender, m.subject, m.body
FROM deliveries d JOIN messages m ON m.id = d.message_id
WHERE d.status = 'QUEUED' AND d.next_attempt_at <= now()
ORDER BY d.next_attempt_at, d.id
LIMIT 1
FOR UPDATE OF d SKIP LOCKED;
```

*Plain words:* "Give me the oldest delivery that is due. Lock that row so nobody else can take it. If another worker already locked the oldest row, **skip it** and give me the next one instead of waiting."

**B. Look up suppressions for a whole recipient list in one query**

```sql
SELECT email, reason, caused_by_event_id, created_at
FROM suppressions WHERE email = ANY (?);   -- ? is a text array
```

**C. Store an event, once**

```sql
INSERT INTO bounce_events (event_id, email, type, detail) VALUES (?, ?, ?, ?)
ON CONFLICT (event_id) DO NOTHING;
```

The JDBC call `executeUpdate()` returns `1` for a new event and `0` for a repeat. That number is how Java knows whether it is a replay.

**D. Count recent soft bounces**

```sql
SELECT count(*) FROM bounce_events
WHERE email = ? AND type = 'SOFT_BOUNCE'
  AND received_at > now() - make_interval(days => ?);
```

**E. Lock by address**

```sql
SELECT pg_advisory_xact_lock(hashtextextended(?, 0));
```

*Plain words:* "Take a lock named after this email address. If someone else holds the same name, wait. The lock disappears automatically when my transaction ends."

## 7.7 Failure → mechanism, with the actual timeline

**Failure 1 — Two workers send the same delivery.**
Without `SKIP LOCKED`, both run the claim query at the same time and both receive row 1. With `FOR UPDATE SKIP LOCKED`, worker A locks row 1 and worker B receives row 2.
*I tested this with two real sessions:* A held row 1 for 3 seconds; B started 1 second later, got row 2, and finished in **0.03 s** (it did not wait).

**Failure 2 — Two soft bounces counted at once (the lost update).**
Address `busy@x.com` already has 1 soft bounce. Two new events arrive together.

| Time | Without the lock | With the per-address lock |
|---|---|---|
| t1 | Event A inserts (count A sees: 1 old + A = 2) | A takes the lock, inserts, counts 2, commits, releases |
| t2 | Event B inserts. B cannot see A's uncommitted row, so B counts 1 old + B = **2** | B was waiting; now it takes the lock, inserts, counts **3** → suppress |
| Result | Three soft bounces exist, **nobody noticed**, address is not suppressed | Suppressed at the third, as the rule says |

PostgreSQL's default `READ COMMITTED` does not stop this: each transaction only sees *committed* rows. *I tested the lock with two sessions:* a second session asking for the **same** key waited **2.03 s**; a session asking for a **different** key waited **0.03 s**.

**Failure 3 — Half-saved state.** The worker marks a delivery `FAILED` and records the hard bounce **in one transaction**. If the app dies between them, both roll back and the row is still `QUEUED`.

**Failure 4 — Replay of the same event.** Covered by the `event_id` primary key and `ON CONFLICT DO NOTHING`.

## 7.8 Transactions in this system

| Where | What commits together |
|---|---|
| `EmailService.send` | message row + all delivery rows (suppression lookup included) |
| `EmailService.recordBounce` | lock + event + count + suppression row |
| `DeliveryWorker.processOne` | claim + suppression re-check + send + status update (+ bounce record) |

We stay on `READ COMMITTED`. We do **not** need `SERIALIZABLE`, because every race has a precise tool: `SKIP LOCKED` for claiming, primary keys for duplicates, one advisory lock for counting.

---

# PART 8 — Low-level design and request flows

## 8.1 Classes and responsibilities

```mermaid
classDiagram
    class Main {
        +main(args)
    }
    class Api {
        -route(exchange) Reply
        -readJson(exchange, type)
        +start(port)
        +stop()
    }
    class EmailService {
        +send(SendRequest) SendReceipt
        +getMessage(UUID) MessageView
        +recordBounce(BounceRequest) BounceReceipt
        +recordBounce(Connection, eventId, type, email, detail) BounceReceipt
        +getSuppression(email) SuppressionView
        +normalizeOrNull(raw)$ String
    }
    class SuppressionPolicy {
        +decide(EventType, softCount)$ Decision
    }
    class EmailRepository {
        +insertMessage()
        +insertDelivery()
        +claimNextDue() Claimed
        +findSuppressions()
        +lockAddress()
        +insertBounceEvent()
        +countRecentSoftBounces()
        +insertSuppression()
    }
    class DeliveryWorker {
        +start(threads, pollMillis)
        +processOne() boolean
    }
    class MailTransport {
        <<interface>>
        +send(from, to, subject, body) Result
    }
    class SimulatedTransport
    class Db {
        +read(Work)
        +inTransaction(Work)
    }
    class Failure
    class Models

    Main --> Api
    Main --> DeliveryWorker
    Api --> EmailService
    Api --> Models
    EmailService --> EmailRepository
    EmailService --> SuppressionPolicy
    EmailService --> Db
    EmailService ..> Failure
    DeliveryWorker --> EmailRepository
    DeliveryWorker --> EmailService : records bounces
    DeliveryWorker --> MailTransport
    DeliveryWorker --> Db
    SimulatedTransport ..|> MailTransport
```

## 8.2 The three layers in simple words

- **API layer (`Api`)** — the front desk. It understands HTTP and JSON and nothing else. It does not decide whether a message is valid; it only translates.
- **Service layer (`EmailService`, `SuppressionPolicy`, `DeliveryWorker`)** — the brain. It owns the rules and decides where transactions begin and end.
- **Data layer (`EmailRepository`, `Db`)** — the filing room. Repository methods run one SQL statement each on a connection **they are handed**, so the caller chooses which statements share a transaction.

**Where validation happens:** `EmailService` (rules and messages), with the database `CHECK`s as a second wall.
**Where the unique feature's rule lives:** the *decision* in `SuppressionPolicy`; the *orchestration* (lock, store, count, apply) in `EmailService.recordBounce(Connection, …)`; the *enforcement* in `EmailService.send` and `DeliveryWorker.processOne`.

## 8.3 Flow 1 — a normal successful request

```mermaid
sequenceDiagram
    participant C as Client
    participant A as Api
    participant S as EmailService
    participant R as EmailRepository
    participant P as PostgreSQL
    participant W as DeliveryWorker
    participant T as SimulatedTransport

    C->>A: POST /messages {to: ann@example.com ...}
    A->>S: send(SendRequest)
    S->>S: validate + normalize
    S->>P: BEGIN
    S->>R: insertMessage
    R->>P: INSERT messages
    S->>R: findSuppressions(recipients)
    R->>P: SELECT ... WHERE email = ANY(?)
    P-->>R: (none)
    S->>R: insertDelivery(QUEUED)
    R->>P: INSERT deliveries
    S->>P: COMMIT
    A-->>C: 202 {"messageId":...,"recipients":[QUEUED]}
    Note over W,P: some time later, in the background
    W->>P: BEGIN; claim (FOR UPDATE SKIP LOCKED)
    W->>P: re-check suppression (none)
    W->>T: send(...)
    T-->>W: ACCEPTED (250)
    W->>P: UPDATE deliveries SET status='SENT'; COMMIT
```

**What reaches the API:** the JSON. **Java classes that run:** `Api` → `EmailService` → `EmailRepository`; later `DeliveryWorker` → `EmailRepository` → `SimulatedTransport`. **PostgreSQL:** 1 insert into `messages`, 1 `SELECT` on `suppressions`, 1 insert into `deliveries`, then later one claim and one update. **Response:** `202`.

## 8.4 Flow 2 — the unique feature, with both checkpoints

Setup: `late@example.com` has no bounce yet.

```mermaid
sequenceDiagram
    participant C as Client
    participant S as EmailService
    participant P as PostgreSQL
    participant W as DeliveryWorker
    participant H as Mail provider

    C->>S: POST /messages to late@example.com (sendAfterSeconds=15)
    S->>P: checkpoint 1: not suppressed, insert QUEUED
    S-->>C: 202 QUEUED
    H->>S: POST /webhooks/bounces COMPLAINT late@example.com
    S->>P: BEGIN; lock(late@); insert event; policy says suppress
    S->>P: INSERT suppressions; COMMIT
    S-->>H: 200 suppressed=true (COMPLAINT)
    Note over W,P: 15 seconds later the delivery is due
    W->>P: BEGIN; claim row
    W->>P: checkpoint 2: SELECT suppressions -> FOUND
    W->>P: UPDATE status='SUPPRESSED'; COMMIT
    Note over W: transport.send is never called
```

If you only had checkpoint 1, this message would be sent. That is the bug this feature exists to prevent.

## 8.5 Flow 3 — an invalid request

`POST /messages` with `{"from":"nope","to":["bad","A@x.com"],"subject":"","body":"","sendAfterSeconds":99999}`.

1. `Api.readJson` parses the JSON into `SendRequest` (types are correct, so parsing succeeds).
2. `EmailService.send` collects **all** problems (it does not stop at the first) and throws `Failure.badRequest("VALIDATION_FAILED", …)`.
3. **No database call happens.** Nothing is stored.
4. `Api.handle` catches `Failure` and writes the response. *I ran exactly this against the real server:*

```
HTTP/1.1 400 Bad Request
{"code":"VALIDATION_FAILED","message":"from must be a valid email address; subject must be 1 to 200 characters; body must be 1 to 100000 characters; sendAfterSeconds must be between 0 and 3600; invalid recipient: bad"}
```

Other real responses from my run: a broken body gives `400 INVALID_JSON`; a typo field `sendAfterSecond` gives `400 INVALID_JSON … Unrecognized field`; `GET /messages/not-a-uuid` gives `400 INVALID_ID`; `DELETE /messages/<id>` gives `405 METHOD_NOT_ALLOWED`; `GET /nothing` gives `404 NOT_FOUND`.

## 8.6 Flow 4 — a concurrent scenario: two soft bounces at once

Address already has 1 soft bounce. Reports `soft-1` and `soft-2` arrive in the same millisecond.

```mermaid
sequenceDiagram
    participant A as Report soft-1 (txn A)
    participant B as Report soft-2 (txn B)
    participant P as PostgreSQL

    A->>P: BEGIN; pg_advisory_xact_lock('busy@x.com')  (granted)
    B->>P: BEGIN; pg_advisory_xact_lock('busy@x.com')  (WAITS)
    A->>P: insert event soft-1; count = 2; policy: no
    A->>P: COMMIT (lock released)
    P-->>B: lock granted
    B->>P: insert event soft-2; count = 3; policy: SUPPRESS
    B->>P: INSERT suppressions; COMMIT
```

`EmailIntegrationTest.threeSoftBouncesSuppressEvenWhenTheyArriveTogether` runs this scenario with two real threads.

## 8.7 What happens when the worker's mail server answers

| Transport answer | Worker action (all in the same transaction) |
|---|---|
| `ACCEPTED` | status `SENT`, `attempts + 1`, `sent_at = now()` |
| `PERMANENT_FAILURE` (550) | status `FAILED`, then **record `HARD_BOUNCE`** (event id `delivery-<id>-permanent`) → address suppressed |
| `TEMPORARY_FAILURE`, attempts < 4 | stays `QUEUED`, `next_attempt_at = now() + base × 2^(attempts−1)` seconds |
| `TEMPORARY_FAILURE`, attempts = 4 | status `FAILED`, then **record `SOFT_BOUNCE`** (event id `delivery-<id>-gave-up`) |

Event ids built from the delivery id mean that even if this step were somehow repeated, the `event_id` primary key would stop a second event.


---

# PART 9 — System design deep dive

Each topic uses the same shape: **Problem → example → chosen design → why it works → trade-off → at larger scale.**

## 9.1 Where is the bottleneck?

- **Problem.** Something will limit throughput first.
- **Example.** Peak 1,160 deliveries per second (Part 4), each taking 0.2 s to send.
- **Chosen design.** The likely first bottleneck is **the worker transaction that stays open while the mail server is slow**. Each in-flight send holds one database connection and one row lock. 230 sends in flight = 230 connections.
- **Why this is the weak point.** PostgreSQL connections are heavy (each is a separate server process). The database is idle most of those 0.2 seconds, just holding a seat. The *accept* path is not the bottleneck: ~460 short inserts per second is easy.
- **Trade-off.** We bought a very simple crash story (rollback puts the row back) and paid with long transactions.
- **Larger scale.** Split it into three short steps: *claim and mark `SENDING` with a lease (commit) → call the mail server (no transaction) → record the result (commit)*. A lease is an expiry time; if the worker dies, another worker may take the row after the lease runs out. This costs more states and more code, and it moves you from "rollback is the recovery" to "expiry is the recovery." See Part 11.

## 9.2 How indexes affect the important queries

- **Problem.** The worker asks "which due delivery is next?" thousands of times per hour.
- **Example.** 400,040 rows, 40 queued.
- **Chosen design.** A **partial index** on `(next_attempt_at, id) WHERE status = 'QUEUED'`.
- **Why it works.** The index only holds the 40 queued rows. The database reads it from the front and stops after one row. **Measured: 6 buffers, 0.05 ms, versus 5,335 buffers, 31 ms** with a full scan. As finished rows pile up (millions per month), the index does not grow; the full scan would get slower every day.
- **Trade-off.** Every status change into or out of `QUEUED` updates the index. That is cheap but not free.
- **Larger scale.** Partition `deliveries` by time (monthly) so old data can be dropped as a whole partition, and keep the partial index per partition.

## 9.3 What happens when requests arrive at the same time?

Three different races, three different tools:

| Race | Example | Tool | Where |
|---|---|---|---|
| Two workers want the same delivery | 4 threads drain 30 rows | `FOR UPDATE SKIP LOCKED` | `EmailRepository.claimNextDue` |
| Two events for the same address | two soft bounces together | advisory lock keyed by address | `EmailRepository.lockAddress` |
| The same event sent twice at once | provider retries while the first request is still running | primary key on `event_id` + `ON CONFLICT DO NOTHING` | `insertBounceEvent` |

- **Why not just use `SERIALIZABLE`?** It would also catch the second race, but by *failing* one transaction with an error that the app must catch and retry. The advisory lock makes the second report simply wait a few milliseconds and succeed. It is easier to reason about.
- **Trade-off of the advisory lock.** `hashtextextended` turns the address into a number. Two *different* addresses could, very rarely, get the same number and then wait for each other. That is harmless (a short delay), never wrong.
- **Larger scale.** With many database servers, locks do not cross servers. You would route all events for one address to one partition (for example by hashing the address) so one process owns that address.

## 9.4 Where is a transaction needed?

| Operation | Why it must be one transaction |
|---|---|
| Accept a message | A message without delivery rows is mail that will never be sent; delivery rows without a message break the join |
| Record a bounce | The event, the count and the suppression must agree |
| Worker finishes a delivery | "Mark `FAILED`" and "record hard bounce" must both happen or neither |

Reads such as `GET /messages/{id}` use two separate statements without a transaction. A reader could see the message header, and a moment later see a delivery that was updated in between. That is fine for a status page.

## 9.5 What happens if the database is unavailable?

- **Problem.** PostgreSQL restarts, or the network drops.
- **Example.** You run `docker compose stop db` while the app is running.
- **Chosen design.** `Db` sets `connectTimeout=3s` and `socketTimeout=30s`, so requests fail in seconds instead of hanging. `Failure.fromSql` maps connection errors to **`503 DATABASE_UNAVAILABLE`** (the caller is told to retry later, and sees no SQL text). Worker threads catch the exception, log one line, sleep 2 s, and try again, so they come back by themselves when the database returns.
- **What was verified.** I ran the server without a reachable database: every database-backed route answered `503` with the JSON error, and the workers kept looping and logging, without crashing.
- **Why nothing is lost.** Only messages whose `COMMIT` succeeded were acknowledged with `202`. Everything else the client sees as an error and must retry.
- **Trade-off (important and honest).** If the database dies *after* `COMMIT` but *before* the HTTP response reaches the client, the client sees an error but the message *was* saved. A client retry would then send a duplicate. This is the "ambiguous failure" problem and the reason real APIs offer idempotency keys (Part 14).
- **Larger scale.** A primary with a standby that can take over, a connection pool with health checks, and a circuit breaker so the API fails fast instead of piling up threads.

## 9.6 How are invalid or duplicate requests handled?

- **Invalid:** rejected at the front with `400` and **all** problems listed. The database `CHECK`s catch anything that slips past (defence in depth).
- **Duplicate bounce event:** harmless (`duplicate:true`). This is **implemented and tested**.
- **Duplicate recipients inside one request:** merged by normalization; `UNIQUE (message_id, recipient)` backs it up.
- **Duplicate `POST /messages` from a client retry:** **not protected.** Two calls = two emails. This is a known gap. The fix (future option): the client sends `Idempotency-Key: <uuid>`; we store it in a table with a `UNIQUE` constraint and return the original response for a repeat.

## 9.7 What data must stay consistent?

1. **Every `deliveries` row has a `messages` row** (foreign key).
2. **A suppressed address never receives mail** after the suppression commits and before the worker's check (checkpoint 2).
3. **`suppressions` always has an explaining event** (foreign key).
4. **A soft-bounce count never loses an event** (advisory lock).
5. **Status and the real world agree as well as possible.** `SENT` means the transport said yes. A crash after the transport said yes but before `COMMIT` breaks this, as explained next.

## 9.8 How the design avoids losing or corrupting information (and the one gap)

- **Problem.** The process can crash anywhere.
- **Chosen design.**
  - *Crash before the transport call:* rollback → the row is still `QUEUED` → another worker sends it. **Nothing lost.**
  - *Crash after the transport said "accepted" but before `COMMIT`:* rollback → row is `QUEUED` → it will be sent **again**. **Possible duplicate email.**
- **Why we accept this.** This is **at-least-once** delivery. To get *exactly once* you would need the mail server to remember what you already told it, and plain SMTP does not give you that. Most email systems choose "maybe twice" over "maybe never," because a lost password reset is worse than two receipts. Mitigation in real systems: put a unique `Message-ID` header per delivery so downstream systems can recognise duplicates.
- **Trade-off.** The opposite choice (mark the row `SENDING` first, then send) would be at-most-once: a crash would leave it stuck in `SENDING` and the mail might never go. Neither is perfect; you must choose.
- **Same idea for the suppression rule:** there is no guard against a bounce arriving during the few milliseconds of an in-flight send, because nothing can recall an email.

## 9.9 How does the design behave as users and data grow?

| Grows | Effect | First response |
|---|---|---|
| Deliveries (2 GB/day at the assumed size) | Table and its indexes get big; vacuum takes longer | Delete or archive old rows; partition by month |
| Bodies (≈ 20 GB/day) | The largest cost by far | Short retention for bodies; templates instead of full HTML; object storage |
| Bounce events | Slow growth (45 MB/day) | Keep; archive after a year |
| Suppression list | Grows with the customer base, ~7.5 GB at 50 M addresses | Still a primary-key lookup; add a cache in front if lookups get hot |
| Concurrent workers | More lock traffic on the queue | `SKIP LOCKED` scales to many workers for a while; then use a real queue |

## 9.10 Simple now vs. redesign triggers

| Simple now | Redesign when you observe… |
|---|---|
| New JDBC connection per call (`Db`) | Connection setup shows up as latency, or connection count nears the limit → add a pool |
| Transaction held during send | In-flight sends push connections beyond what the database can hold → lease-based claim (Part 11) |
| One `deliveries` table as queue | Queue rows/second exceed what one primary can write, or you need many independent consumers → a real queue |
| Global suppression list | A customer wants its own list, or complaints from one customer should not block everyone → add `customer_id` to the key (Part 10) |
| No authentication | Anything beyond localhost → API keys, and signed webhooks |
| Polling every 300 ms | Idle polling wastes connections → `LISTEN/NOTIFY` or longer sleeps with jitter |

## 9.11 Topic that does not apply

**Caching.** Not needed: every hot read is a primary-key lookup or an index probe measured in tens of microseconds. Adding a cache would add a new way for the suppression list to be wrong (a stale "not suppressed" is exactly the failure this project prevents). Only add one after measuring.

---

# PART 10 — Failures, edge cases and trade-offs

## 10.1 Concrete scenarios

| # | What goes wrong | What the user sees | What the system does |
|---|---|---|---|
| 1 | Recipient mailbox does not exist | Status `FAILED`, then address `SUPPRESSED` for later sends | Worker records a hard bounce in the same transaction |
| 2 | Receiving server is "busy" | Status `QUEUED` with `attempts` 1, 2, 3 and a growing `nextAttemptAt` | Exponential backoff (base × 1, 2, 4) |
| 3 | Still failing after 4 tries | `FAILED` | One soft bounce recorded; after 3 such events in 7 days, the address is suppressed |
| 4 | Bounce arrives while mail waits in the queue | `SUPPRESSED` instead of `SENT` | Checkpoint 2 in the worker |
| 5 | Bounce arrives *during* the send | `SENT` (it left before the bounce was known) | Nothing can recall it; the *next* message is suppressed |
| 6 | Provider re-sends a webhook | Same response with `duplicate:true` | Primary key stops the replay |
| 7 | Two reports for one address at once | Correct suppression at the 3rd | Advisory lock |
| 8 | App crashes mid-send | Delivery still `QUEUED` and gets sent after restart (possibly twice if the crash was after the mail server accepted) | Rollback + at-least-once |
| 9 | Database is down | `503`, workers log and retry | Timeouts and retry loops |
| 10 | Client retries `POST /messages` after a timeout | **Two emails** | *Not handled* — known gap |
| 11 | Someone types `Gone@Example.COM` | Suppressed the same as `gone@example.com` | Normalization + `CHECK` |
| 12 | A real person is suppressed by mistake | Their mail is skipped forever | *No removal endpoint* — known gap (production systems need an audited "remove from suppression" action) |
| 13 | A message with 50 recipients where 10 are suppressed | `202`, with 40 `QUEUED` and 10 `SUPPRESSED` | One lookup for the whole list |
| 14 | Worker holds a row while the mail server hangs | Row stays locked; other workers skip it | Fine for a demo; the main reason to switch to leases (Part 11) |

## 10.2 Design alternatives

### A. Where does the queue live?

| Option A: `deliveries` table in PostgreSQL | Option B: separate broker (Kafka / SQS / RabbitMQ) |
|---|---|
| Accept = one transaction, no gap between "stored" and "queued." Easy to inspect with SQL. Fewer parts | Built for high throughput and many consumers; independent scaling |
| Limited by one database; polling | Two writes to keep in sync (database + broker) unless you use an "outbox" pattern; more to run |
| **Chosen** — correctness and clarity over throughput | Reasonable when queue rate or number of consumers outgrows one primary |

### B. When is the transaction open during sending?

| Option A: claim, send and update in one transaction | Option B: claim with a lease, commit, send, then record |
|---|---|
| Crash = automatic rollback. Very little code | No long transactions or held connections |
| Holds a connection and a row lock for the whole send | More states (`SENDING`), a lease timer, and a "reaper" for expired leases |
| **Chosen** | Reasonable as soon as sends are slow or many (Part 4 shows 230 in flight) |

### C. When to check suppression

| Option A: only when accepting | Option B: accepting **and** right before sending |
|---|---|
| One lookup | Two lookups |
| Misses bounces that arrive while mail waits (hours for big campaigns) | Catches them |
| — | **Chosen** (that is the feature) |

### D. How to apply a new suppression to already-queued mail

| Option A: **lazy** — the worker notices at dispatch | Option B: **eager** — on suppression, immediately `UPDATE deliveries … SET status='SUPPRESSED'` for that address |
|---|---|
| One mechanism; always correct | Status page updates instantly |
| Queued rows stay `QUEUED` until their turn | Second mechanism to keep correct; the update would wait on rows a worker currently has locked |
| **Chosen** | Good addition later *on top of* the lazy check, never instead of it |

### E. How to stop two soft bounces being miscounted

| Option A: advisory lock per address | Option B: `SERIALIZABLE` isolation | Option C: a counter row with `UPDATE … SET n = n + 1` |
|---|---|---|
| Waits, then succeeds | Fails one transaction; the app must retry | Atomic increment; but the 7-day window needs a second structure |
| **Chosen** | Fine, more code | Hides the audit trail unless you also keep events |

### F. Scope of the suppression list

| Option A: global (one list for all customers) | Option B: per customer |
|---|---|
| Simple; hard bounces are true for everyone (the mailbox does not exist) | A customer's complaint should usually not block another customer's legitimate mail |
| **Chosen for the demo** | What a multi-tenant product usually does for *complaints*, while keeping hard bounces global. Add `customer_id` to the key |

### G. One row per message or per recipient?

| Option A: one row per message with a list of recipients | Option B: one `deliveries` row per recipient |
|---|---|
| Smaller | Each recipient has its own status, retry time and suppression |
| Cannot represent "one of two bounced" | **Chosen** |

## 10.3 Honest limitations of the working project

- No authentication, no per-customer quota, no unsubscribe link, no real SMTP, no DKIM/SPF/DMARC.
- At-least-once: a rare duplicate is possible after a crash.
- `POST /messages` is not idempotent for client retries.
- Suppression cannot be removed or expire.
- A new JDBC connection per call; workers poll even when idle.
- No load test was run. Throughput numbers in Part 4 are planning assumptions, not benchmarks.

---

# PART 11 — How the design could scale

## Stage 0 — What the Java + PostgreSQL version can reasonably handle

For a small product (say up to tens of thousands of emails per day, bursts of a few hundred per second to the *queue*): one app container, one database, two worker threads. The accept path does a few small inserts. I did not load-test it, so treat "tens of thousands per day" as a comfortable guess, not a promise.

## Stage 1 — What becomes slow or fragile first

1. **Worker connections** held during each send.
2. **Connection churn:** `Db` opens a new connection every call, and idle workers do it every 300 ms.
3. **`deliveries` growth** (vacuum, index size, slow deletes).
4. **Per-recipient-domain throttling is missing.** Gmail and others limit how fast you may send them mail. Without a throttle, a big campaign to one domain will see temporary failures (`4xx`), which our system would count as soft bounces. *This is a real correctness risk of the current design at scale.*

## Stage 2 — What you would measure to confirm

| Question | Measure |
|---|---|
| Are workers connection-bound? | `pg_stat_activity`: count of `idle in transaction` sessions; connection count vs `max_connections` |
| Is the queue backing up? | Age of the oldest `QUEUED` due row (`now() - min(next_attempt_at)`) |
| Is the queue query degrading? | `EXPLAIN (ANALYZE, BUFFERS)` of the claim query; index size |
| Is accept slow? | p95/p99 latency of `POST /messages`, split by DB time |
| Are we hurting reputation? | Hard bounce rate and complaint rate per customer and per day |
| Are throttled domains failing? | Share of `4xx` replies by recipient domain |

## Stage 3 — First practical improvements (in this order)

1. **Add a connection pool** (for example HikariCP). Cheap, big effect.
2. **Switch to lease-based claiming:** one short transaction sets `status='SENDING', lease_until=now()+60s`; send outside any transaction; a second short transaction records the result. A background "reaper" returns expired `SENDING` rows to `QUEUED`. *Cost:* two more states and a recovery path to test, and a wider duplicate window (crash after send, before result).
3. **Add per-domain pacing** (a small `domain_limits` table or in-memory token buckets inside each worker). *Cost:* fairness decisions, and shared state across workers.
4. **Retention job** that deletes old bodies and, later, partitions `deliveries` by month.
5. **Idempotency keys** for `POST /messages`.

## Stage 4 — Changes that become justified at much larger scale (FUTURE options only)

| Change | Why | Cost |
|---|---|---|
| A real queue (Kafka / SQS) between accept and send | Many consumers, replay, throughput beyond one primary | Two systems to keep consistent (outbox pattern); more to operate |
| Suppression service + cache (e.g. Redis) | Millions of lookups per second | Cache can be stale; a stale "not suppressed" breaks the feature, so you need careful invalidation or very short expiry |
| Workers partitioned by recipient domain | Natural throttling lanes and isolation of slow providers | Rebalancing, hot partitions (everyone mails Gmail) |
| Sharding by customer | Write volume beyond one primary | Cross-customer queries and a global hard-bounce list become harder |
| Separate bounce-intake pipeline | Parse real bounce emails and provider feedback loops | Parsing is messy and provider-specific |

**Do not assume more components make it better.** Every item above adds a way to fail. The right order is: measure, fix the cheapest thing, measure again.


---

# PART 12 — Complete working Java project

## 12.1 Folder tree

```
email-delivery-system/
├── pom.xml                                   build recipe (Maven)
├── Dockerfile                                builds the app image
├── compose.yaml                              starts PostgreSQL + the app
├── .dockerignore
├── .gitignore
├── db/
│   └── schema.sql                            the four tables, constraints and indexes
└── src/
    ├── main/java/learning/email/
    │   ├── Main.java                         wiring and startup
    │   ├── Api.java                          HTTP routes and JSON
    │   ├── Models.java                       request/response shapes
    │   ├── Failure.java                      clean errors
    │   ├── Db.java                           connections and transactions
    │   ├── EmailService.java                 business rules, validation, bounce handling
    │   ├── SuppressionPolicy.java            the unique feature's pure rule
    │   ├── EmailRepository.java              all SQL
    │   ├── DeliveryWorker.java               background sending and retries
    │   ├── MailTransport.java                the "outside world" interface
    │   └── SimulatedTransport.java           the fake mail server
    └── test/java/learning/email/
        ├── SuppressionPolicyTest.java        unit tests (run during docker build)
        └── EmailIntegrationTest.java         real-database tests (skipped unless TEST_DB_URL is set)
```

**Reading order that makes sense:** `schema.sql` → `Models` → `SuppressionPolicy` → `EmailService` → `EmailRepository` → `DeliveryWorker` → `Api` → the rest.

**A short Java vocabulary for this project**

- **`record`**: a short way to write a class that only holds data. `record RecipientStatus(String recipient, String status, String detail) {}` automatically gives you a constructor and accessors like `recipient()`.
- **package-private** (no `public` keyword): visible only inside the package `learning.email`. Almost everything here is package-private on purpose; only `Main` is public.
- **lambda** `c -> repo.insertMessage(c, …)`: a small function passed as a value. `Db.inTransaction(c -> …)` means "open a connection, run this code with it, commit if it finishes, roll back if it throws."
- **`final class`**: a class nobody can extend.

---

## 12.2 Build and run files

### `pom.xml`

- **Importance:** Without it Maven does not know what to download or how to produce the runnable jar.
- **Purpose:** Declares Java 17, three dependencies (PostgreSQL driver, Jackson for JSON, JUnit for tests) and packs everything into one jar with `Main` as the entry point.
- **Connections:** Used by the `Dockerfile` (`mvn package`). The jar name `email-delivery-system.jar` is copied in the Dockerfile's second stage.
- **What to notice:** The *only* runtime libraries are the driver and Jackson. The HTTP server comes with the JDK. `ServicesResourceTransformer` keeps the driver's registration file so `DriverManager` can find PostgreSQL inside the fat jar, and the `<filters>` block removes signature files that would make a merged jar refuse to start.

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>

  <groupId>learning</groupId>
  <artifactId>email-delivery-system</artifactId>
  <version>1.0.0</version>

  <properties>
    <maven.compiler.release>17</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>

  <dependencies>
    <!-- PostgreSQL JDBC driver. The HTTP server comes from the JDK itself. -->
    <dependency>
      <groupId>org.postgresql</groupId>
      <artifactId>postgresql</artifactId>
      <version>42.7.8</version>
    </dependency>
    <!-- Reads and writes JSON. Used only in Api.java. -->
    <dependency>
      <groupId>com.fasterxml.jackson.core</groupId>
      <artifactId>jackson-databind</artifactId>
      <version>2.16.1</version>
    </dependency>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>5.11.4</version>
      <scope>test</scope>
    </dependency>
  </dependencies>

  <build>
    <finalName>email-delivery-system</finalName>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.13.0</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.5.2</version>
      </plugin>
      <plugin>
        <!-- Builds one runnable jar that contains the driver and Jackson. -->
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-shade-plugin</artifactId>
        <version>3.6.0</version>
        <executions>
          <execution>
            <phase>package</phase>
            <goals><goal>shade</goal></goals>
            <configuration>
              <createDependencyReducedPom>false</createDependencyReducedPom>
              <transformers>
                <transformer implementation="org.apache.maven.plugins.shade.resource.ManifestResourceTransformer">
                  <mainClass>learning.email.Main</mainClass>
                </transformer>
                <!-- Keeps the driver's service file so DriverManager can find PostgreSQL inside the fat jar. -->
                <transformer implementation="org.apache.maven.plugins.shade.resource.ServicesResourceTransformer"/>
              </transformers>
              <filters>
                <filter>
                  <artifact>*:*</artifact>
                  <excludes>
                    <!-- Signature files from signed dependencies make a merged jar fail to start. -->
                    <exclude>META-INF/*.SF</exclude>
                    <exclude>META-INF/*.DSA</exclude>
                    <exclude>META-INF/*.RSA</exclude>
                  </excludes>
                </filter>
              </filters>
            </configuration>
          </execution>
        </executions>
      </plugin>
    </plugins>
  </build>
</project>
```

### `Dockerfile`

- **Importance:** Lets anyone build and run without installing Java or Maven.
- **Purpose:** Stage 1 compiles and runs the unit tests; stage 2 is a small Java runtime holding only the jar, running as a non-root user.
- **Connections:** Reads `pom.xml` and `src/`; used by the `app` service in `compose.yaml`.
- **What to notice:** Two stages keep source code and Maven out of the final image. `USER 10001:10001` means a break-in does not get root inside the container. The integration test is skipped during the image build because `TEST_DB_URL` is not set there.

```dockerfile
# Stage 1: compile, run the unit tests, and build one runnable jar.
# (The integration test is skipped here because it only runs when TEST_DB_URL is set.)
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn -B -q package

# Stage 2: only a Java runtime and the jar. No Maven, no source code.
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /build/target/email-delivery-system.jar /app/email-delivery-system.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/email-delivery-system.jar"]
```

### `compose.yaml`

- **Importance:** One command starts the database and the app in the right order.
- **Purpose:** Defines two containers. The `db` container loads `db/schema.sql` the first time its volume is created. The `app` container waits until the database reports healthy.
- **Connections:** Mounts `db/schema.sql`; builds the app from the `Dockerfile`; passes settings to `Main` as environment variables (`DB_URL`, `WORKER_THREADS`, `RETRY_BASE_SECONDS`, …).
- **What to notice:** Both published ports are bound to `127.0.0.1`, so only your computer can reach them (the demo has no login). `RETRY_BASE_SECONDS: "1"` makes retries take seconds, not minutes. The schema runs **only on a fresh volume**: if you change `schema.sql` later, run `docker compose down -v` to recreate it.

```yaml
# Two containers:
#   db   PostgreSQL: messages, deliveries (the queue), bounce events and the suppression list
#   app  the Java API plus the background delivery workers

services:
  db:
    image: postgres:17-alpine
    environment:
      POSTGRES_DB: email
      POSTGRES_USER: email
      POSTGRES_PASSWORD: learning-only
    volumes:
      # Named volume: data survives "docker compose down", but not "docker compose down -v".
      - email-data:/var/lib/postgresql/data
      # Scripts in this folder run once, when the data volume is empty.
      - ./db/schema.sql:/docker-entrypoint-initdb.d/001-schema.sql:ro
    ports:
      # Only for you: lets psql or the optional integration test on your computer reach the database.
      # Port 5433 (not 5432) so it does not clash with a PostgreSQL you may already have installed.
      - "127.0.0.1:5433:5432"
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U email -d email"]
      interval: 2s
      timeout: 3s
      retries: 30

  app:
    build: .
    image: email-delivery-learning:local
    restart: unless-stopped
    environment:
      DB_URL: jdbc:postgresql://db:5432/email
      DB_USER: email
      DB_PASSWORD: learning-only
      PORT: "8080"
      WORKER_THREADS: "2"
      # Short waits so a retry demo takes seconds, not minutes. Real systems use minutes.
      RETRY_BASE_SECONDS: "1"
      SIMULATED_SEND_DELAY_MILLIS: "100"
    ports:
      # Bound to this computer only. The demo has no login, so it must not be reachable from outside.
      - "127.0.0.1:8080:8080"
    depends_on:
      db:
        condition: service_healthy

volumes:
  email-data:
```

### `.dockerignore` and `.gitignore`

- **Importance:** Small but practical: they stop `target/`, `.git` and notes from being copied into the image, and stop build output from being committed.
- **Purpose / Connections / Notice:** `.dockerignore` is read by `docker build`; `.gitignore` by Git. Nothing else depends on them.

```text
target
.git
*.md
```

```text
target/
*.class
.idea/
*.iml
```

---

## 12.3 Database

### `db/schema.sql`

- **Importance:** The source of truth for correctness. Without it the app has nowhere to store anything, and most of the safety rules (unique keys, checks, foreign keys) live here.
- **Purpose:** Creates `messages`, `deliveries` (also the queue), `bounce_events` and `suppressions`, plus two indexes.
- **Connections:** Loaded by Postgres via `compose.yaml`. Every SQL string in `EmailRepository` assumes these names and constraints.
- **What to notice:** The `CHECK (recipient = lower(recipient))` lines, the **partial index** `WHERE status = 'QUEUED'`, and `suppressions.caused_by_event_id` pointing at `bounce_events`.

```sql
-- Email Delivery System: database schema.
-- Docker Compose runs this file once, the first time the database volume is created.

-- One row per email the client asked us to send. Shared by all its recipients.
CREATE TABLE messages (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    sender     text        NOT NULL CHECK (length(sender) BETWEEN 3 AND 254),
    subject    text        NOT NULL CHECK (length(subject) BETWEEN 1 AND 200),
    body       text        NOT NULL CHECK (length(body) BETWEEN 1 AND 100000),
    created_at timestamptz NOT NULL DEFAULT now()
);

-- One row per (message, recipient). This is the real unit of delivery:
-- one recipient can bounce while another succeeds, so each needs its own status.
CREATE TABLE deliveries (
    id              bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    message_id      uuid        NOT NULL REFERENCES messages (id),
    -- The CHECK makes sure nobody can store "Bob@X.com" next to "bob@x.com".
    -- The suppression lookup depends on every address being lower-case.
    recipient       text        NOT NULL CHECK (recipient = lower(recipient)),
    status          text        NOT NULL CHECK (status IN ('QUEUED', 'SENT', 'FAILED', 'SUPPRESSED')),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    -- The worker only picks rows whose time has come. Retries and delayed sends both use this.
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    detail          text,       -- last error, or the reason a delivery was suppressed
    sent_at         timestamptz,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    -- Same address listed twice in one message must not produce two emails.
    UNIQUE (message_id, recipient)
);

-- The worker's question is always "which QUEUED rows are due, oldest first?".
-- A partial index keeps it tiny: SENT/FAILED rows (the vast majority over time) are not in it.
CREATE INDEX deliveries_due_idx ON deliveries (next_attempt_at, id) WHERE status = 'QUEUED';

-- Every bounce or complaint we are told about. This is both the audit log
-- and the duplicate filter: event_id is the primary key, so replaying the same event does nothing.
CREATE TABLE bounce_events (
    event_id    text        PRIMARY KEY CHECK (length(event_id) BETWEEN 1 AND 100),
    email       text        NOT NULL CHECK (email = lower(email)),
    type        text        NOT NULL CHECK (type IN ('HARD_BOUNCE', 'SOFT_BOUNCE', 'COMPLAINT')),
    detail      text,
    received_at timestamptz NOT NULL DEFAULT now()
);

-- Supports "how many soft bounces did this address have in the last 7 days?".
CREATE INDEX bounce_events_email_time_idx ON bounce_events (email, received_at);

-- THE UNIQUE FEATURE: addresses we must never send to again.
-- If a row exists, the address is suppressed. The primary key makes "suppress twice" harmless.
CREATE TABLE suppressions (
    email              text        PRIMARY KEY CHECK (email = lower(email)),
    reason             text        NOT NULL CHECK (reason IN ('HARD_BOUNCE', 'COMPLAINT', 'SOFT_BOUNCE_LIMIT')),
    caused_by_event_id text        NOT NULL REFERENCES bounce_events (event_id),
    created_at         timestamptz NOT NULL DEFAULT now()
);
```

---

## 12.4 Java source

### `Main.java`

- **Importance:** The program's entry point. Without it nothing starts.
- **Purpose:** Reads environment variables, creates the objects, starts the HTTP server and worker threads, and registers a shutdown hook.
- **Connections:** Creates `Db`, `EmailRepository`, `EmailService`, `SimulatedTransport`, `DeliveryWorker`, `Api`.
- **What to notice:** It has **no logic**, only wiring. This is called *manual dependency injection*: each object receives what it needs through its constructor, so tests can pass in different ones (the integration test does exactly this with a recording transport).

```java
package learning.email;

/**
 * Wires the pieces together and starts them. No logic of its own.
 * All settings come from environment variables so Docker Compose can change them without a rebuild.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws Exception {
        Db db = new Db(
                env("DB_URL", "jdbc:postgresql://localhost:5432/email"),
                env("DB_USER", "email"),
                env("DB_PASSWORD", "learning-only"));

        EmailRepository repo = new EmailRepository();
        EmailService service = new EmailService(db, repo);
        MailTransport transport = new SimulatedTransport(Long.parseLong(env("SIMULATED_SEND_DELAY_MILLIS", "100")));
        DeliveryWorker worker = new DeliveryWorker(db, repo, service, transport,
                Integer.parseInt(env("RETRY_BASE_SECONDS", "2")));
        Api api = new Api(service, db);

        int port = Integer.parseInt(env("PORT", "8080"));
        api.start(port);
        worker.start(Integer.parseInt(env("WORKER_THREADS", "2")), 300);

        // On "docker compose stop", stop taking requests and let workers finish. A delivery that
        // is mid-send is rolled back and stays QUEUED, so nothing is lost.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            worker.stop();
            api.stop();
        }));
        System.out.println("Email delivery system listening on port " + port);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
```

**Explained.** `public static void main(String[] args)` is where Java starts. `Runtime.getRuntime().addShutdownHook(...)` runs your code when the JVM is asked to stop (for example `docker compose stop`). `env(name, fallback)` returns a default when a variable is unset, so you can run the jar without Docker too.

---

### `Models.java`

- **Importance:** The contract of the API. Without it there is nothing for Jackson to read from or write to.
- **Purpose:** Plain records for each request and response.
- **Connections:** Used by `Api` (JSON), `EmailService` and `EmailRepository` (building results).
- **What to notice:** Times are `String` (ISO-8601) so we need no extra Jackson module. `SendRequest.sendAfterSeconds` is `Integer` (not `int`) so that "missing" is `null`, and we can tell "not provided" from "0".

```java
package learning.email;

import java.util.List;
import java.util.UUID;

/**
 * Plain data shapes: what comes in as JSON and what goes out as JSON.
 * Times are sent as ISO-8601 strings so we do not need any extra Jackson modules.
 */
final class Models {

    private Models() {}

    // ---- requests ----

    /** POST /messages. sendAfterSeconds is optional; it delays the first attempt. */
    record SendRequest(String from, List<String> to, String subject, String body, Integer sendAfterSeconds) {}

    /** POST /webhooks/bounces. type is HARD_BOUNCE, SOFT_BOUNCE or COMPLAINT. */
    record BounceRequest(String eventId, String type, String email, String detail) {}

    // ---- responses ----

    /** What we decided for one recipient at the moment the message was accepted. */
    record RecipientStatus(String recipient, String status, String detail) {}

    record SendReceipt(UUID messageId, String status, List<RecipientStatus> recipients) {}

    record DeliveryView(long id, String recipient, String status, int attempts, String detail,
                        String nextAttemptAt, String sentAt) {}

    record MessageView(UUID id, String from, String subject, String createdAt, List<DeliveryView> deliveries) {}

    /**
     * Result of reporting a bounce. duplicate=true means we had already seen this eventId
     * and changed nothing. softBouncesInWindow counts events of the last 7 days, including this one.
     */
    record BounceReceipt(String eventId, boolean duplicate, boolean suppressed,
                         String suppressionReason, int softBouncesInWindow) {}

    record SuppressionView(String email, String reason, String causedByEventId, String createdAt) {}

    record ErrorBody(String code, String message) {}
}
```

---

### `Failure.java`

- **Importance:** Gives every error a clean shape. Without it, a SQL exception would leak to the caller as an HTML error page or a stack trace.
- **Purpose:** A runtime exception that carries an HTTP status and a short `code`; `fromSql` converts database exceptions to 503/500.
- **Connections:** Thrown by `EmailService`; caught by `Api.handle`.
- **What to notice:** SQLState class `08` means "connection exception." That is how a dead database becomes `503` instead of `500`.

```java
package learning.email;

import java.sql.SQLException;

/**
 * An error we want to show the caller as a clean JSON response.
 * Business rules throw this; Api.java turns it into an HTTP status and body.
 */
final class Failure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    final int status;
    final String code;

    Failure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static Failure badRequest(String code, String message) {
        return new Failure(400, code, message);
    }

    static Failure notFound(String code, String message) {
        return new Failure(404, code, message);
    }

    /**
     * Connection problems (SQLState class 08) and "server is shutting down" (57P01) mean
     * "try again later", so they become 503. Everything else is our bug and becomes 500.
     * Either way the caller never sees SQL text or stack traces.
     */
    static Failure fromSql(SQLException e) {
        String state = e.getSQLState();
        boolean unavailable = state != null && (state.startsWith("08") || state.equals("57P01"));
        if (unavailable) {
            return new Failure(503, "DATABASE_UNAVAILABLE", "The database is not reachable right now. Try again shortly.");
        }
        return new Failure(500, "INTERNAL_ERROR", "Something went wrong on our side.");
    }
}
```

---

### `Db.java`

- **Importance:** Decides what "one transaction" means in this code.
- **Purpose:** Opens a connection and runs your code either with auto-commit (`read`) or inside a transaction (`inTransaction`) that commits on success and rolls back on any exception.
- **Connections:** Used by `EmailService` and `DeliveryWorker`. Repositories receive the `Connection` it opens.
- **What to notice:** Timeouts (`connectTimeout`, `socketTimeout`) so a dead database fails fast. A pool is deliberately left out so the transaction boundary is visible.

```java
package learning.email;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Opens connections and runs a unit of work either on its own or inside one transaction.
 * Repositories never decide where a transaction starts or ends; the service and the worker do,
 * by choosing read(...) or inTransaction(...).
 */
final class Db {

    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final String url;
    private final Properties properties = new Properties();

    Db(String url, String user, String password) {
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        // A dead database should fail a request in seconds, not hang a thread forever.
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("socketTimeout", "30");
    }

    // A new connection per call is slow at high volume. A connection pool is the obvious
    // next step, but it would hide the transaction boundaries this project wants you to see.
    private Connection open() throws SQLException {
        return DriverManager.getConnection(url, properties);
    }

    /** Plain reads. Each statement commits on its own (auto-commit). */
    <T> T read(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            return work.run(connection);
        }
    }

    /**
     * Everything the work does commits together, or none of it does.
     * We stay on PostgreSQL's default isolation level (READ COMMITTED). The races in this
     * system are settled by row locks (SKIP LOCKED), unique keys and one advisory lock,
     * not by a stricter isolation level.
     */
    <T> T inTransaction(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        }
    }
}
```

**Explained.** `@FunctionalInterface` tells the compiler that `Work<T>` has exactly one method, so a lambda can be used wherever a `Work` is expected. In `inTransaction`, `try (Connection connection = open())` is *try-with-resources*: the connection is closed automatically even if something throws. `rollback` failures are attached with `addSuppressed` so the original error is not hidden.

---

### `SuppressionPolicy.java`

- **Importance:** This is **the unique feature's rule**, in about 20 lines. If it is wrong, reputation protection is wrong.
- **Purpose:** Given an event type and the number of recent soft bounces, answers "suppress or not, and why."
- **Connections:** Called only by `EmailService.recordBounce(Connection, …)`. Tested by `SuppressionPolicyTest`.
- **What to notice:** It has **no SQL and no HTTP**, so you can read and test it in isolation. Changing "3 soft bounces" to "5" is a one-line change, and nothing else moves.

```java
package learning.email;

/**
 * The suppression rule, kept free of SQL and HTTP so it is easy to read and to unit test.
 *
 * Why these rules exist: mailbox providers (Gmail, Outlook...) judge a sender by how often its
 * mail bounces or gets reported as spam. Keep mailing dead or angry addresses and the provider
 * starts putting ALL of our customers' mail in spam. So we stop mailing them.
 */
final class SuppressionPolicy {

    private SuppressionPolicy() {}

    enum EventType { HARD_BOUNCE, SOFT_BOUNCE, COMPLAINT }

    /** Three soft bounces inside the window means the address is not healthy. */
    static final int SOFT_BOUNCE_LIMIT = 3;
    static final int WINDOW_DAYS = 7;

    record Decision(boolean suppress, String reason) {
        static final Decision NO = new Decision(false, null);
    }

    /**
     * @param softBouncesInWindow soft bounces for this address in the window, counting the event being decided
     */
    static Decision decide(EventType type, int softBouncesInWindow) {
        switch (type) {
            // The mailbox does not exist, or the person said "this is spam". One strike is enough:
            // retrying later cannot fix either one.
            case HARD_BOUNCE:
                return new Decision(true, "HARD_BOUNCE");
            case COMPLAINT:
                return new Decision(true, "COMPLAINT");
            // Mailbox full, server busy... can be temporary, so we give it a few chances.
            case SOFT_BOUNCE:
                return softBouncesInWindow >= SOFT_BOUNCE_LIMIT
                        ? new Decision(true, "SOFT_BOUNCE_LIMIT")
                        : Decision.NO;
            default:
                throw new IllegalStateException("Unhandled event type " + type);
        }
    }
}
```

**Explained.** `static final int SOFT_BOUNCE_LIMIT = 3` is a constant. The `switch` over an `enum` lists every event type, and the `default` branch throws, so adding a fourth event type without deciding its rule fails loudly instead of silently doing nothing. `Decision.NO` is a shared "do nothing" answer.

---

### `EmailService.java`

- **Importance:** The most important class. It enforces the rules, owns the transactions, and implements both **accept-time suppression (checkpoint 1)** and the **bounce-recording algorithm**.
- **Purpose:** `send` validates and stores a message; `recordBounce` applies the suppression rule; `getMessage` and `getSuppression` read.
- **Connections:** Called by `Api` and by `DeliveryWorker` (the Connection-taking `recordBounce`). Uses `EmailRepository`, `SuppressionPolicy`, `Db`, `Failure`.
- **What to notice:** (1) `send` collects *all* validation problems before failing. (2) The suppression lookup and the inserts are in **one** transaction. (3) `recordBounce` has two forms: one opens its own transaction (for the webhook), the other joins the caller's (for the worker). The order inside is: **lock → insert event → count → decide → suppress.**

```java
package learning.email;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Business rules live here: validation, "accept the message and decide who is suppressed",
 * and "record a bounce and decide whether to suppress". The service owns the transaction
 * boundaries; the repository only runs SQL.
 */
final class EmailService {

    static final int MAX_RECIPIENTS = 50;
    static final int MAX_DELAY_SECONDS = 3600;

    // Deliberately simple. The only real proof an address works is delivering to it.
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final Db db;
    private final EmailRepository repo;

    EmailService(Db db, EmailRepository repo) {
        this.db = db;
        this.repo = repo;
    }

    // ------------------------------------------------------------------
    // Core flow: accept a message
    // ------------------------------------------------------------------

    Models.SendReceipt send(Models.SendRequest req) throws SQLException {
        List<String> problems = new ArrayList<>();

        String from = normalizeOrNull(req.from());
        if (from == null) {
            problems.add("from must be a valid email address");
        }
        String subject = req.subject() == null ? "" : req.subject().strip();
        if (subject.isEmpty() || subject.length() > 200) {
            problems.add("subject must be 1 to 200 characters");
        }
        String body = req.body() == null ? "" : req.body();
        if (body.isBlank() || body.length() > 100_000) {
            problems.add("body must be 1 to 100000 characters");
        }
        int delay = req.sendAfterSeconds() == null ? 0 : req.sendAfterSeconds();
        if (delay < 0 || delay > MAX_DELAY_SECONDS) {
            problems.add("sendAfterSeconds must be between 0 and " + MAX_DELAY_SECONDS);
        }

        // LinkedHashSet removes duplicates (a@x.com listed twice, or A@X.com and a@x.com)
        // while keeping the order the caller gave us.
        Set<String> recipients = new LinkedHashSet<>();
        if (req.to() == null || req.to().isEmpty()) {
            problems.add("to must contain at least one address");
        } else {
            for (String raw : req.to()) {
                String address = normalizeOrNull(raw);
                if (address == null) {
                    problems.add("invalid recipient: " + raw);
                } else {
                    recipients.add(address);
                }
            }
            if (recipients.size() > MAX_RECIPIENTS) {
                problems.add("a message can have at most " + MAX_RECIPIENTS + " recipients");
            }
        }
        if (!problems.isEmpty()) {
            throw Failure.badRequest("VALIDATION_FAILED", String.join("; ", problems));
        }

        UUID messageId = UUID.randomUUID();
        final int firstAttemptDelay = delay;

        // One transaction: the message, the suppression check and every delivery row commit
        // together. A crash in the middle leaves nothing half-saved.
        List<Models.RecipientStatus> statuses = db.inTransaction(c -> {
            repo.insertMessage(c, messageId, from, subject, body);

            // CHECKPOINT 1 of the suppression feature: do not even queue mail for known-bad addresses.
            Map<String, EmailRepository.Suppression> blocked = repo.findSuppressions(c, recipients);

            List<Models.RecipientStatus> result = new ArrayList<>();
            for (String recipient : recipients) {
                EmailRepository.Suppression s = blocked.get(recipient);
                if (s != null) {
                    String detail = "suppressed: " + s.reason();
                    repo.insertDelivery(c, messageId, recipient, "SUPPRESSED", detail, 0);
                    result.add(new Models.RecipientStatus(recipient, "SUPPRESSED", detail));
                } else {
                    repo.insertDelivery(c, messageId, recipient, "QUEUED", null, firstAttemptDelay);
                    result.add(new Models.RecipientStatus(recipient, "QUEUED", null));
                }
            }
            return result;
        });
        return new Models.SendReceipt(messageId, "ACCEPTED", statuses);
    }

    Models.MessageView getMessage(UUID id) throws SQLException {
        return db.read(c -> repo.loadMessage(c, id))
                .orElseThrow(() -> Failure.notFound("MESSAGE_NOT_FOUND", "No message with id " + id));
    }

    // ------------------------------------------------------------------
    // The unique feature: bounce-aware suppression
    // ------------------------------------------------------------------

    /** Entry point for the webhook: validates, then runs the rule in its own transaction. */
    Models.BounceReceipt recordBounce(Models.BounceRequest req) throws SQLException {
        List<String> problems = new ArrayList<>();

        String eventId = req.eventId() == null ? "" : req.eventId().strip();
        if (eventId.isEmpty() || eventId.length() > 100) {
            problems.add("eventId must be 1 to 100 characters");
        }
        SuppressionPolicy.EventType type = null;
        try {
            type = SuppressionPolicy.EventType.valueOf(req.type() == null ? "" : req.type());
        } catch (IllegalArgumentException e) {
            problems.add("type must be one of HARD_BOUNCE, SOFT_BOUNCE, COMPLAINT");
        }
        String email = normalizeOrNull(req.email());
        if (email == null) {
            problems.add("email must be a valid email address");
        }
        String detail = req.detail();
        if (detail != null && detail.length() > 500) {
            problems.add("detail must be at most 500 characters");
        }
        if (!problems.isEmpty()) {
            throw Failure.badRequest("VALIDATION_FAILED", String.join("; ", problems));
        }

        final SuppressionPolicy.EventType eventType = type;
        return db.inTransaction(c -> recordBounce(c, eventId, eventType, email, detail));
    }

    /**
     * The rule itself. It takes a Connection so the delivery worker can call it inside ITS
     * transaction: "mark this delivery FAILED" and "record the bounce" then commit together.
     *
     * Steps: lock the address, store the event once, count soft bounces, apply the policy.
     */
    Models.BounceReceipt recordBounce(Connection c, String eventId, SuppressionPolicy.EventType type,
                                      String email, String detail) throws SQLException {
        // Serialize all work for this address. Needed so that two soft-bounce reports arriving
        // together cannot both stop at "only 2 so far".
        repo.lockAddress(c, email);

        boolean firstTime = repo.insertBounceEvent(c, eventId, email, type.name(), detail);
        int softBounces = repo.countRecentSoftBounces(c, email, SuppressionPolicy.WINDOW_DAYS);

        // A replayed event must not run the rule again: same event, same effect, once.
        if (firstTime) {
            SuppressionPolicy.Decision decision = SuppressionPolicy.decide(type, softBounces);
            if (decision.suppress()) {
                repo.insertSuppression(c, email, decision.reason(), eventId);
            }
        }

        var suppression = repo.findSuppression(c, email);
        return new Models.BounceReceipt(eventId, !firstTime, suppression.isPresent(),
                suppression.map(EmailRepository.Suppression::reason).orElse(null), softBounces);
    }

    Models.SuppressionView getSuppression(String rawEmail) throws SQLException {
        String email = normalizeOrNull(rawEmail);
        if (email == null) {
            throw Failure.badRequest("VALIDATION_FAILED", "email must be a valid email address");
        }
        return db.read(c -> repo.findSuppression(c, email))
                .map(s -> new Models.SuppressionView(s.email(), s.reason(), s.causedByEventId(), s.createdAt()))
                .orElseThrow(() -> Failure.notFound("NOT_SUPPRESSED", email + " is not suppressed"));
    }

    // ------------------------------------------------------------------

    /**
     * Trims and lower-cases, then checks the shape. Returns null when it is not an address.
     * Strictly speaking the part before @ can be case-sensitive; in practice almost no
     * provider treats it that way, and treating "Bob@x.com" and "bob@x.com" as different
     * would let a suppressed address sneak through by changing capitals.
     */
    static String normalizeOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        String email = raw.strip().toLowerCase(Locale.ROOT);
        if (email.length() < 3 || email.length() > 254 || !EMAIL.matcher(email).matches()) {
            return null;
        }
        return email;
    }
}
```

**Explained.**

- `LinkedHashSet`: a set (no duplicates) that remembers insertion order. That is how `A@X.com` and `a@x.com` collapse into one recipient.
- `db.inTransaction(c -> { … })`: the lambda receives the open connection. Everything inside commits together.
- `final int firstAttemptDelay = delay;`: Java lambdas may only use variables that never change after assignment; this copy makes that explicit.
- `recordBounce(Connection c, …)`: the heart of the feature. `repo.lockAddress` serializes events for one address. `repo.insertBounceEvent` returns `false` for a replay, and then `if (firstTime)` skips the rule, so a replay has **no effect**. Notice that the count is read *after* the insert, so it includes the current event, which matches what `SuppressionPolicy.decide` expects.
- `normalizeOrNull`: trims, lower-cases and checks a simple pattern. It returns `null` instead of throwing so callers can build a list of all problems.

---

### `EmailRepository.java`

- **Importance:** All database access is here. Without it nothing is stored or read.
- **Purpose:** One method per SQL statement. Methods take a `Connection` instead of opening their own.
- **Connections:** Called by `EmailService` and `DeliveryWorker`. Uses tables from `schema.sql`.
- **What to notice:** `claimNextDue` (the queue), `findSuppressions` (one query for many recipients using `ANY (?)` with a SQL array), `lockAddress` (advisory lock), `insertBounceEvent` (returns whether the row was new). Delays use `now() + (? * interval '1 second')` so the **database** clock decides, not the app server's.

```java
package learning.email;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * All SQL lives here, and nothing else does. Every method takes the Connection it should use,
 * so the caller (service or worker) decides which statements share one transaction.
 */
final class EmailRepository {

    /** A row from the suppressions table. */
    record Suppression(String email, String reason, String causedByEventId, String createdAt) {}

    /** A due delivery joined with the message it belongs to, ready to hand to the transport. */
    record Claimed(long deliveryId, String recipient, int attempts, String sender, String subject, String body) {}

    // ---------- messages and deliveries ----------

    void insertMessage(Connection c, UUID id, String sender, String subject, String body) throws SQLException {
        String sql = "INSERT INTO messages (id, sender, subject, body) VALUES (?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            ps.setString(2, sender);
            ps.setString(3, subject);
            ps.setString(4, body);
            ps.executeUpdate();
        }
    }

    void insertDelivery(Connection c, UUID messageId, String recipient, String status, String detail,
                        int delaySeconds) throws SQLException {
        // The delay is added on the database clock, so app servers with slightly different
        // clocks cannot disagree about when a delivery is due.
        String sql = "INSERT INTO deliveries (message_id, recipient, status, detail, next_attempt_at) "
                + "VALUES (?, ?, ?, ?, now() + (? * interval '1 second'))";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, messageId);
            ps.setString(2, recipient);
            ps.setString(3, status);
            ps.setString(4, detail);
            ps.setInt(5, delaySeconds);
            ps.executeUpdate();
        }
    }

    Optional<Models.MessageView> loadMessage(Connection c, UUID id) throws SQLException {
        Models.MessageView header = null;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT sender, subject, created_at FROM messages WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    header = new Models.MessageView(id, rs.getString("sender"), rs.getString("subject"),
                            rs.getTimestamp("created_at").toInstant().toString(), List.of());
                }
            }
        }
        if (header == null) {
            return Optional.empty();
        }
        List<Models.DeliveryView> deliveries = new ArrayList<>();
        String sql = "SELECT id, recipient, status, attempts, detail, next_attempt_at, sent_at "
                + "FROM deliveries WHERE message_id = ? ORDER BY id";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp sentAt = rs.getTimestamp("sent_at");
                    deliveries.add(new Models.DeliveryView(
                            rs.getLong("id"), rs.getString("recipient"), rs.getString("status"),
                            rs.getInt("attempts"), rs.getString("detail"),
                            rs.getTimestamp("next_attempt_at").toInstant().toString(),
                            sentAt == null ? null : sentAt.toInstant().toString()));
                }
            }
        }
        return Optional.of(new Models.MessageView(header.id(), header.from(), header.subject(),
                header.createdAt(), deliveries));
    }

    // ---------- the queue ----------

    /**
     * Picks the oldest due delivery and locks its row for the rest of the transaction.
     *
     * FOR UPDATE locks the row so no other worker can take it.
     * SKIP LOCKED makes other workers walk past locked rows instead of waiting for them.
     * Together: many workers can share one table-as-queue and no two ever get the same row.
     */
    Optional<Claimed> claimNextDue(Connection c) throws SQLException {
        String sql = "SELECT d.id, d.recipient, d.attempts, m.sender, m.subject, m.body "
                + "FROM deliveries d JOIN messages m ON m.id = d.message_id "
                + "WHERE d.status = 'QUEUED' AND d.next_attempt_at <= now() "
                + "ORDER BY d.next_attempt_at, d.id "
                + "LIMIT 1 "
                + "FOR UPDATE OF d SKIP LOCKED";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return Optional.empty();
            }
            return Optional.of(new Claimed(rs.getLong("id"), rs.getString("recipient"), rs.getInt("attempts"),
                    rs.getString("sender"), rs.getString("subject"), rs.getString("body")));
        }
    }

    void markSent(Connection c, long deliveryId, int attempts, String detail) throws SQLException {
        update(c, "UPDATE deliveries SET status = 'SENT', attempts = ?, detail = ?, sent_at = now(), "
                + "updated_at = now() WHERE id = ?", attempts, detail, deliveryId);
    }

    void markSuppressed(Connection c, long deliveryId, String detail) throws SQLException {
        update(c, "UPDATE deliveries SET status = 'SUPPRESSED', detail = ?, updated_at = now() WHERE id = ?",
                detail, deliveryId);
    }

    void markFailed(Connection c, long deliveryId, int attempts, String detail) throws SQLException {
        update(c, "UPDATE deliveries SET status = 'FAILED', attempts = ?, detail = ?, updated_at = now() "
                + "WHERE id = ?", attempts, detail, deliveryId);
    }

    void reschedule(Connection c, long deliveryId, int attempts, String detail, int delaySeconds) throws SQLException {
        update(c, "UPDATE deliveries SET attempts = ?, detail = ?, "
                + "next_attempt_at = now() + (? * interval '1 second'), updated_at = now() WHERE id = ?",
                attempts, detail, delaySeconds, deliveryId);
    }

    // ---------- suppression (the unique feature) ----------

    Optional<Suppression> findSuppression(Connection c, String email) throws SQLException {
        return Optional.ofNullable(findSuppressions(c, List.of(email)).get(email));
    }

    /** One query for a whole recipient list, so a 50-recipient message costs one lookup, not 50. */
    Map<String, Suppression> findSuppressions(Connection c, Collection<String> emails) throws SQLException {
        Map<String, Suppression> found = new HashMap<>();
        String sql = "SELECT email, reason, caused_by_event_id, created_at FROM suppressions WHERE email = ANY (?)";
        Array emailArray = c.createArrayOf("text", emails.toArray());
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setArray(1, emailArray);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.put(rs.getString("email"), new Suppression(rs.getString("email"), rs.getString("reason"),
                            rs.getString("caused_by_event_id"), rs.getTimestamp("created_at").toInstant().toString()));
                }
            }
        } finally {
            emailArray.free();
        }
        return found;
    }

    /**
     * Takes a lock that is held until the transaction ends and is keyed by the email address.
     * Two bounce reports for the same address now run one after the other. Without it, two
     * reports could each count "2 soft bounces", neither see the third, and nobody suppresses.
     * The lock is advisory: PostgreSQL does not attach it to any row, it only makes callers who
     * ask for the same key wait for each other. Different addresses never block each other.
     */
    void lockAddress(Connection c, String email) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
            ps.setString(1, email);
            ps.execute();
        }
    }

    /** Returns false when this eventId was already stored (the provider re-sent it). */
    boolean insertBounceEvent(Connection c, String eventId, String email, String type, String detail)
            throws SQLException {
        String sql = "INSERT INTO bounce_events (event_id, email, type, detail) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (event_id) DO NOTHING";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, eventId);
            ps.setString(2, email);
            ps.setString(3, type);
            ps.setString(4, detail);
            return ps.executeUpdate() == 1;
        }
    }

    int countRecentSoftBounces(Connection c, String email, int windowDays) throws SQLException {
        String sql = "SELECT count(*) FROM bounce_events WHERE email = ? AND type = 'SOFT_BOUNCE' "
                + "AND received_at > now() - make_interval(days => ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, email);
            ps.setInt(2, windowDays);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** If the address is already suppressed we keep the ORIGINAL reason and event. */
    void insertSuppression(Connection c, String email, String reason, String eventId) throws SQLException {
        String sql = "INSERT INTO suppressions (email, reason, caused_by_event_id) VALUES (?, ?, ?) "
                + "ON CONFLICT (email) DO NOTHING";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, email);
            ps.setString(2, reason);
            ps.setString(3, eventId);
            ps.executeUpdate();
        }
    }

    // ---------- small helper ----------

    private static void update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
```

**Explained.**

- `PreparedStatement` with `?` placeholders: values are sent separately from the SQL, which prevents SQL injection.
- `FOR UPDATE OF d SKIP LOCKED`: lock only the `deliveries` row (not the `messages` row), and skip rows other workers have locked.
- `pg_advisory_xact_lock(hashtextextended(?, 0))`: `hashtextextended` turns the text into a 64-bit number; `xact` means the lock is released automatically at `COMMIT` or `ROLLBACK`, so you cannot forget to unlock.
- `ON CONFLICT … DO NOTHING`: "if this key already exists, silently skip." `executeUpdate()` then returns 0.
- `record Suppression` and `record Claimed`: tiny data holders used only between repository and callers.

---

### `DeliveryWorker.java`

- **Importance:** This is the "delivery" in the title. It also holds **checkpoint 2** of the unique feature.
- **Purpose:** Threads that repeatedly call `processOne()`: claim a due row, re-check suppression, send, record the outcome.
- **Connections:** Uses `Db`, `EmailRepository`, `EmailService.recordBounce`, `MailTransport`.
- **What to notice:** Everything in `processOne` is **one transaction**. The suppression re-check comes **before** `transport.send`. Permanent failures and exhausted retries record bounces **in the same transaction** as the status change.

```java
package learning.email;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Background threads that take QUEUED deliveries from PostgreSQL and send them.
 * The queue is just the deliveries table, which means "accepted" and "queued" can never
 * disagree: they are the same row, saved in the same transaction.
 */
final class DeliveryWorker {

    /** After this many failed tries a delivery is given up on. */
    static final int MAX_ATTEMPTS = 4;

    private final Db db;
    private final EmailRepository repo;
    private final EmailService service;
    private final MailTransport transport;
    private final int retryBaseSeconds;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running = true;

    DeliveryWorker(Db db, EmailRepository repo, EmailService service, MailTransport transport, int retryBaseSeconds) {
        this.db = db;
        this.repo = repo;
        this.service = service;
        this.transport = transport;
        this.retryBaseSeconds = retryBaseSeconds;
    }

    void start(int threadCount, long pollMillis) {
        for (int i = 1; i <= threadCount; i++) {
            Thread t = new Thread(() -> loop(pollMillis), "delivery-worker-" + i);
            // Daemon threads never keep the JVM alive on their own; Main's shutdown hook calls stop().
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }
    }

    void stop() {
        running = false;
        threads.forEach(Thread::interrupt);
    }

    private void loop(long pollMillis) {
        while (running) {
            try {
                // Keep going while there is work; sleep only when the queue is empty.
                if (!processOne()) {
                    Thread.sleep(pollMillis);
                }
            } catch (InterruptedException e) {
                return;
            } catch (SQLException | RuntimeException e) {
                // The database being down must not kill the worker. Log it, wait, try again.
                System.err.println("[worker] " + Thread.currentThread().getName() + " problem: " + e.getMessage());
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    /**
     * Handles at most one delivery. Returns true if it found one, false if the queue was empty.
     * Public to the package so tests can drive the worker one step at a time.
     *
     * Everything below runs in ONE transaction, which gives us the crash story for free:
     * if the process dies before COMMIT, PostgreSQL rolls back, the row is unlocked and still
     * QUEUED, and another worker picks it up. The cost: the row stays locked while we talk to
     * the mail server. Fine for a demo, a known limit for real SMTP (see the guide, Part 10).
     */
    boolean processOne() throws SQLException {
        return db.inTransaction(c -> {
            var claimed = repo.claimNextDue(c);
            if (claimed.isEmpty()) {
                return false;
            }
            EmailRepository.Claimed d = claimed.get();

            // CHECKPOINT 2 of the suppression feature. The message may have waited in the queue
            // for minutes or hours; a bounce could have been reported since we accepted it.
            // Looking again right before sending is what makes the rule trustworthy.
            var suppression = repo.findSuppression(c, d.recipient());
            if (suppression.isPresent()) {
                repo.markSuppressed(c, d.deliveryId(), "suppressed: " + suppression.get().reason());
                System.out.println("[worker] skipped " + d.recipient() + " (suppressed: " + suppression.get().reason() + ")");
                return true;
            }

            MailTransport.Result result = transport.send(d.sender(), d.recipient(), d.subject(), d.body());
            int attempts = d.attempts() + 1;

            switch (result.outcome()) {
                case ACCEPTED:
                    repo.markSent(c, d.deliveryId(), attempts, result.detail());
                    break;

                case PERMANENT_FAILURE:
                    // The provider says this mailbox will never work. Fail the delivery and record
                    // a hard bounce in the same transaction. The event id is derived from the
                    // delivery id, so even a replay could not create a second event.
                    repo.markFailed(c, d.deliveryId(), attempts, result.detail());
                    service.recordBounce(c, "delivery-" + d.deliveryId() + "-permanent",
                            SuppressionPolicy.EventType.HARD_BOUNCE, d.recipient(), result.detail());
                    break;

                case TEMPORARY_FAILURE:
                    if (attempts >= MAX_ATTEMPTS) {
                        // Out of retries. One more strike against this address.
                        repo.markFailed(c, d.deliveryId(), attempts, result.detail());
                        service.recordBounce(c, "delivery-" + d.deliveryId() + "-gave-up",
                                SuppressionPolicy.EventType.SOFT_BOUNCE, d.recipient(), result.detail());
                    } else {
                        // Exponential backoff: wait base, 2*base, 4*base... so a struggling
                        // mail server is not hammered while it recovers.
                        int delay = retryBaseSeconds * (1 << (attempts - 1));
                        repo.reschedule(c, d.deliveryId(), attempts, result.detail(), delay);
                    }
                    break;
            }
            return true;
        });
    }
}
```

**Explained.**

- `volatile boolean running`: makes sure the stop request written by one thread is seen by the others.
- `t.setDaemon(true)`: the JVM may exit even if these threads are running.
- `loop`: if `processOne` found work, loop again immediately; otherwise sleep (`pollMillis`). The `catch (SQLException | RuntimeException e)` keeps the thread alive when the database is down.
- `processOne` returns `boolean` from inside a lambda; `return false` means "queue empty."
- Backoff: `retryBaseSeconds * (1 << (attempts - 1))` is base × 1, 2, 4 for attempts 1, 2, 3. `1 << n` is "2 to the power n."
- `MAX_ATTEMPTS = 4`: after the 4th failed attempt, give up.

---

### `MailTransport.java` and `SimulatedTransport.java`

- **Importance:** They separate "our queue logic" from "talking to the world." Without the interface, the worker would be welded to one fake server.
- **Purpose:** `MailTransport` says "send and tell me one of three outcomes." `SimulatedTransport` implements it with fixed rules by recipient domain.
- **Connections:** The worker depends only on the interface. `Main` plugs in the simulator; tests plug in their own.
- **What to notice:** The three outcomes mirror real SMTP reply classes (2xx accepted, 4xx try later, 5xx never). The simulator **never contacts a real server**, so you cannot spam anyone by accident.

```java
package learning.email;

/**
 * The part that talks to the outside world (in real life: an SMTP server or a provider API).
 * The worker only knows this interface, so swapping the simulator for real SMTP later
 * would not touch any queue or suppression logic.
 */
interface MailTransport {

    /** Same three outcomes real SMTP gives us: 2xx accepted, 4xx try later, 5xx never going to work. */
    enum Outcome { ACCEPTED, TEMPORARY_FAILURE, PERMANENT_FAILURE }

    record Result(Outcome outcome, String detail) {}

    Result send(String from, String to, String subject, String body);
}
```

```java
package learning.email;

import java.util.Locale;

/**
 * A pretend mail server so the demo needs no real SMTP account and never emails a real person.
 * The recipient's domain decides what happens, which makes every scenario repeatable.
 */
final class SimulatedTransport implements MailTransport {

    private final long delayMillis;

    SimulatedTransport(long delayMillis) {
        this.delayMillis = delayMillis;
    }

    @Override
    public Result send(String from, String to, String subject, String body) {
        // Real network calls are slow. The pause also makes it easier to watch two workers
        // share the queue in the logs.
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(Outcome.TEMPORARY_FAILURE, "451 interrupted while sending");
        }

        String domain = to.substring(to.indexOf('@') + 1).toLowerCase(Locale.ROOT);
        Result result;
        if (domain.equals("hardbounce.test")) {
            result = new Result(Outcome.PERMANENT_FAILURE, "550 5.1.1 mailbox does not exist");
        } else if (domain.equals("softbounce.test")) {
            result = new Result(Outcome.TEMPORARY_FAILURE, "452 4.2.2 mailbox is full");
        } else {
            result = new Result(Outcome.ACCEPTED, "250 accepted");
        }
        System.out.println("[smtp-simulator] to=" + to + " -> " + result.detail());
        return result;
    }
}
```

**Explained.** `@Override` tells the compiler "this method must match one in the interface"; if you misspell the name you get a compile error instead of a silent new method. The sleep stands in for real network time.

---

### `Api.java`

- **Importance:** The only door into the system. Without it, there is no HTTP.
- **Purpose:** Starts the JDK HTTP server, routes requests, reads JSON, writes JSON, and turns every exception into a safe JSON error.
- **Connections:** Calls `EmailService` for everything; uses `Models` and `Failure`.
- **What to notice:** No business rule lives here. The `route` method is a plain list of `if` statements so you can see every endpoint at once. Unknown JSON fields are **rejected** (the default for Jackson), so typos become errors.

```java
package learning.email;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Executors;

/**
 * The HTTP layer. It does three things only: pick the route, turn JSON into Java objects,
 * and turn results and errors back into JSON. No business rule is decided here.
 */
final class Api {

    private static final int MAX_BODY_BYTES = 512 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EmailService service;
    private final Db db;
    private HttpServer server;

    Api(EmailService service, Db db) {
        this.service = service;
        this.db = db;
    }

    /** What a route returns: a status code, a body, and optionally a Location header. */
    private record Reply(int status, Object body, String location) {
        Reply(int status, Object body) {
            this(status, body, null);
        }
    }

    void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handle);
        // A small fixed pool: requests wait their turn instead of the JVM running out of threads.
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
    }

    void stop() {
        if (server != null) {
            server.stop(1);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        Reply reply;
        try {
            reply = route(exchange);
        } catch (Failure f) {
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (SQLException e) {
            // Full detail goes to our log; the caller only sees a safe summary.
            System.err.println("[api] database error: " + e.getMessage());
            Failure f = Failure.fromSql(e);
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (RuntimeException e) {
            e.printStackTrace();
            reply = new Reply(500, new Models.ErrorBody("INTERNAL_ERROR", "Something went wrong on our side."));
        }
        write(exchange, reply);
    }

    private Reply route(HttpExchange ex) throws IOException, SQLException {
        String method = ex.getRequestMethod();
        String[] parts = ex.getRequestURI().getRawPath().split("/");
        // "/messages/abc".split("/") gives ["", "messages", "abc"], so real segments start at 1.
        int n = parts.length - 1;

        if (n == 1 && parts[1].equals("health")) {
            requireMethod(method, "GET");
            db.read(c -> c.createStatement().execute("SELECT 1"));
            return new Reply(200, java.util.Map.of("status", "ok"));
        }
        if (n == 1 && parts[1].equals("messages")) {
            requireMethod(method, "POST");
            Models.SendReceipt receipt = service.send(readJson(ex, Models.SendRequest.class));
            return new Reply(202, receipt, "/messages/" + receipt.messageId());
        }
        if (n == 2 && parts[1].equals("messages")) {
            requireMethod(method, "GET");
            return new Reply(200, service.getMessage(parseUuid(parts[2])));
        }
        if (n == 2 && parts[1].equals("webhooks") && parts[2].equals("bounces")) {
            requireMethod(method, "POST");
            return new Reply(200, service.recordBounce(readJson(ex, Models.BounceRequest.class)));
        }
        if (n == 2 && parts[1].equals("suppressions")) {
            requireMethod(method, "GET");
            String email = URLDecoder.decode(parts[2], StandardCharsets.UTF_8);
            return new Reply(200, service.getSuppression(email));
        }
        throw Failure.notFound("NOT_FOUND", "No such route: " + method + " " + ex.getRequestURI().getPath());
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new Failure(405, "METHOD_NOT_ALLOWED", "Use " + expected + " for this route");
        }
    }

    private static UUID parseUuid(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw Failure.badRequest("INVALID_ID", "Message ids look like 3f2b8c1e-...; got: " + text);
        }
    }

    private static <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        // Read one byte more than the limit so we can tell "exactly at the limit" from "too big".
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new Failure(413, "BODY_TOO_LARGE", "Request body is larger than " + MAX_BODY_BYTES + " bytes");
        }
        if (bytes.length == 0) {
            throw Failure.badRequest("EMPTY_BODY", "Send a JSON body");
        }
        try {
            return JSON.readValue(bytes, type);
        } catch (JsonProcessingException e) {
            // Unknown field names are rejected on purpose: a typo like "sendAfterSecond" should be an error, not ignored.
            throw Failure.badRequest("INVALID_JSON", "Could not read the JSON body: " + e.getOriginalMessage());
        }
    }

    private static void write(HttpExchange ex, Reply reply) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(reply.body());
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if (reply.location() != null) {
            ex.getResponseHeaders().set("Location", reply.location());
        }
        ex.sendResponseHeaders(reply.status(), payload.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(payload);
        }
    }
}
```

**Explained.**

- `server.createContext("/", this::handle)`: send every path to `handle`; `this::handle` is a *method reference* (shorthand for a lambda).
- `Executors.newFixedThreadPool(16)`: at most 16 requests run at once; extra ones wait.
- `parts = path.split("/")`: `"/messages/abc"` becomes `["", "messages", "abc"]`, which is why real segments start at index 1.
- `readNBytes(MAX_BODY_BYTES + 1)`: reading one byte more than the limit tells us whether the body was too large without reading an unlimited stream.
- `handle` has three `catch` blocks: `Failure` (our own errors), `SQLException` (mapped through `Failure.fromSql`) and `RuntimeException` (a bug; logged, and the caller sees a generic 500).

---

## 12.5 Tests

### `SuppressionPolicyTest.java`

- **Importance:** Proves the unique feature's rule without a database. It runs during `docker build`, so a broken rule fails the build.
- **Purpose:** Hard bounce and complaint suppress at once; soft bounces suppress at exactly 3; address normalization and rejection.
- **Connections:** Tests `SuppressionPolicy` and `EmailService.normalizeOrNull`.
- **What to notice:** `@Test` marks a test method. Tests are tiny because the rule was kept free of SQL.

```java
package learning.email;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import learning.email.SuppressionPolicy.Decision;
import learning.email.SuppressionPolicy.EventType;
import org.junit.jupiter.api.Test;

/** Pure rule tests: no database, so they run during "docker build" too. */
class SuppressionPolicyTest {

    @Test
    void oneHardBounceSuppresses() {
        Decision d = SuppressionPolicy.decide(EventType.HARD_BOUNCE, 0);
        assertTrue(d.suppress());
        assertEquals("HARD_BOUNCE", d.reason());
    }

    @Test
    void oneComplaintSuppresses() {
        assertEquals("COMPLAINT", SuppressionPolicy.decide(EventType.COMPLAINT, 0).reason());
    }

    @Test
    void softBouncesAreForgivenUntilTheLimit() {
        assertFalse(SuppressionPolicy.decide(EventType.SOFT_BOUNCE, 1).suppress());
        assertFalse(SuppressionPolicy.decide(EventType.SOFT_BOUNCE, 2).suppress());
        Decision third = SuppressionPolicy.decide(EventType.SOFT_BOUNCE, 3);
        assertTrue(third.suppress());
        assertEquals("SOFT_BOUNCE_LIMIT", third.reason());
    }

    @Test
    void addressesAreNormalizedBeforeAnyCheck() {
        assertEquals("bob@example.com", EmailService.normalizeOrNull("  Bob@Example.COM "));
    }

    @Test
    void badAddressesAreRejected() {
        assertNull(EmailService.normalizeOrNull("not-an-email"));
        assertNull(EmailService.normalizeOrNull("a@b"));
        assertNull(EmailService.normalizeOrNull("two words@x.com"));
        assertNull(EmailService.normalizeOrNull(null));
    }
}
```

### `EmailIntegrationTest.java`

- **Importance:** The only place where concurrency and the two checkpoints are *proven* against a real PostgreSQL. **It was compiled but not run in my sandbox (Verification status).**
- **Purpose:** 11 tests: normal send, accept-time suppression, dispatch-time suppression, duplicate event, concurrent soft bounces, 4 workers sharing 30 rows, permanent failure, retry-then-give-up, validation, 404, and "the indexes the design relies on exist."
- **Connections:** Uses the real `EmailService`, `EmailRepository`, `DeliveryWorker` and `Db`, with small stand-in transports that record or script outcomes.
- **What to notice:** `@EnabledIfEnvironmentVariable` skips the whole class unless `TEST_DB_URL` is set. `@BeforeEach` empties the tables before each test (**so never point it at data you care about**). The worker is driven by calling `processOne()` directly, which makes tests deterministic. `CountDownLatch go` is a starting gate so two threads begin at the same instant.

```java
package learning.email;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Needs a real PostgreSQL with db/schema.sql already applied. It is skipped unless TEST_DB_URL is set:
 *   TEST_DB_URL=jdbc:postgresql://localhost:5432/email TEST_DB_USER=email TEST_DB_PASSWORD=learning-only mvn test
 * WARNING: it empties the tables. Point it at a throw-away database.
 */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class EmailIntegrationTest {

    /** Records every send so tests can prove "this address was never contacted". */
    static final class RecordingTransport implements MailTransport {
        final List<String> sentTo = Collections.synchronizedList(new ArrayList<>());

        @Override
        public Result send(String from, String to, String subject, String body) {
            sentTo.add(to);
            return new Result(Outcome.ACCEPTED, "250 ok");
        }
    }

    /** Always answers the same way, so tests can force a bounce or a temporary failure. */
    static final class FixedTransport implements MailTransport {
        private final Outcome outcome;

        FixedTransport(Outcome outcome) {
            this.outcome = outcome;
        }

        @Override
        public Result send(String from, String to, String subject, String body) {
            return new Result(outcome, "scripted " + outcome);
        }
    }

    private Db db;
    private EmailRepository repo;
    private EmailService service;
    private RecordingTransport transport;
    private DeliveryWorker worker;

    @BeforeEach
    void setUp() throws SQLException {
        db = new Db(System.getenv("TEST_DB_URL"),
                System.getenv().getOrDefault("TEST_DB_USER", "email"),
                System.getenv().getOrDefault("TEST_DB_PASSWORD", "learning-only"));
        db.inTransaction(c -> {
            c.createStatement().execute("TRUNCATE deliveries, messages, suppressions, bounce_events RESTART IDENTITY");
            return null;
        });
        repo = new EmailRepository();
        service = new EmailService(db, repo);
        transport = new RecordingTransport();
        worker = new DeliveryWorker(db, repo, service, transport, 1);
    }

    private Models.SendRequest mail(String... to) {
        return new Models.SendRequest("shop@example.com", List.of(to), "Hello", "Body", null);
    }

    private Models.BounceReceipt report(String eventId, String type, String email) throws SQLException {
        return service.recordBounce(new Models.BounceRequest(eventId, type, email, "test"));
    }

    @Test
    void normalMessageIsQueuedThenSent() throws Exception {
        Models.SendReceipt receipt = service.send(mail("Ann@Example.com", "ann@example.com"));
        // The duplicate (different capitals) collapsed into one recipient.
        assertEquals(1, receipt.recipients().size());
        assertEquals("QUEUED", receipt.recipients().get(0).status());

        assertTrue(worker.processOne());
        assertFalse(worker.processOne()); // queue is now empty

        Models.DeliveryView d = service.getMessage(receipt.messageId()).deliveries().get(0);
        assertEquals("SENT", d.status());
        assertEquals(List.of("ann@example.com"), transport.sentTo);
    }

    @Test
    void hardBounceBlocksFutureMessagesAtAcceptTime() throws Exception {
        Models.BounceReceipt r = report("evt-1", "HARD_BOUNCE", "Gone@Example.com");
        assertTrue(r.suppressed());

        Models.SendReceipt receipt = service.send(mail("gone@example.com", "fine@example.com"));
        assertEquals("SUPPRESSED", receipt.recipients().get(0).status());
        assertEquals("QUEUED", receipt.recipients().get(1).status());

        while (worker.processOne()) { /* drain */ }
        assertEquals(List.of("fine@example.com"), transport.sentTo);
    }

    @Test
    void bounceAfterQueueingIsCaughtAtDispatchTime() throws Exception {
        // Accepted while the address was still healthy...
        Models.SendReceipt receipt = service.send(mail("late@example.com"));
        assertEquals("QUEUED", receipt.recipients().get(0).status());

        // ...then a bounce is reported before the worker gets to it.
        report("evt-2", "COMPLAINT", "late@example.com");

        assertTrue(worker.processOne());
        assertEquals("SUPPRESSED", service.getMessage(receipt.messageId()).deliveries().get(0).status());
        assertTrue(transport.sentTo.isEmpty(), "must never contact a suppressed address");
    }

    @Test
    void duplicateEventIsIgnored() throws Exception {
        report("evt-3", "SOFT_BOUNCE", "dup@example.com");
        Models.BounceReceipt again = report("evt-3", "SOFT_BOUNCE", "dup@example.com");
        assertTrue(again.duplicate());
        assertEquals(1, again.softBouncesInWindow());
    }

    @Test
    void threeSoftBouncesSuppressEvenWhenTheyArriveTogether() throws Exception {
        report("soft-0", "SOFT_BOUNCE", "busy@example.com"); // one already on record
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Models.BounceReceipt>> results = new ArrayList<>();
        for (String id : List.of("soft-1", "soft-2")) {
            results.add(pool.submit(() -> {
                go.await();
                return report(id, "SOFT_BOUNCE", "busy@example.com");
            }));
        }
        go.countDown();
        for (Future<Models.BounceReceipt> f : results) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        // Without the per-address lock both reports could see "2" and neither would suppress.
        Models.SuppressionView s = service.getSuppression("busy@example.com");
        assertEquals("SOFT_BOUNCE_LIMIT", s.reason());
    }

    @Test
    void manyWorkersNeverSendTheSameDeliveryTwice() throws Exception {
        List<String> recipients = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            recipients.add("user" + i + "@example.com");
        }
        service.send(new Models.SendRequest("shop@example.com", recipients.subList(0, 15), "Hi", "Body", null));
        service.send(new Models.SendRequest("shop@example.com", recipients.subList(15, 30), "Hi", "Body", null));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> done = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            done.add(pool.submit(() -> {
                try {
                    while (worker.processOne()) { /* keep taking work */ }
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        for (Future<?> f : done) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(30, transport.sentTo.size());
        assertEquals(30, new java.util.HashSet<>(transport.sentTo).size(), "no recipient got two emails");
    }

    @Test
    void permanentFailureFailsTheDeliveryAndSuppressesTheAddress() throws Exception {
        DeliveryWorker w = new DeliveryWorker(db, repo, service, new FixedTransport(MailTransport.Outcome.PERMANENT_FAILURE), 0);
        Models.SendReceipt receipt = service.send(mail("dead@example.com"));

        assertTrue(w.processOne());

        assertEquals("FAILED", service.getMessage(receipt.messageId()).deliveries().get(0).status());
        assertEquals("HARD_BOUNCE", service.getSuppression("dead@example.com").reason());
    }

    @Test
    void temporaryFailuresRetryThenGiveUpAndCountAsOneSoftBounce() throws Exception {
        // Retry delay of 0 seconds so the test does not have to wait between attempts.
        DeliveryWorker w = new DeliveryWorker(db, repo, service, new FixedTransport(MailTransport.Outcome.TEMPORARY_FAILURE), 0);
        Models.SendReceipt receipt = service.send(mail("full@example.com"));

        for (int i = 0; i < DeliveryWorker.MAX_ATTEMPTS; i++) {
            assertTrue(w.processOne());
        }
        assertFalse(w.processOne()); // nothing left: the delivery is FAILED now

        Models.DeliveryView d = service.getMessage(receipt.messageId()).deliveries().get(0);
        assertEquals("FAILED", d.status());
        assertEquals(DeliveryWorker.MAX_ATTEMPTS, d.attempts());
        // One soft bounce is only a warning: the address is not suppressed yet.
        assertThrows(Failure.class, () -> service.getSuppression("full@example.com"));
        assertEquals(2, report("another-soft", "SOFT_BOUNCE", "full@example.com").softBouncesInWindow());
    }

    @Test
    void validationErrorsAreReportedTogether() {
        Failure f = assertThrows(Failure.class,
                () -> service.send(new Models.SendRequest("nope", List.of("bad"), "", "", 99999)));
        assertEquals("VALIDATION_FAILED", f.code);
        assertTrue(f.getMessage().contains("from"));
        assertTrue(f.getMessage().contains("invalid recipient"));
    }

    @Test
    void unknownMessageIs404() {
        Failure f = assertThrows(Failure.class, () -> service.getMessage(UUID.randomUUID()));
        assertEquals(404, f.status);
    }

    @Test
    void tablesHaveTheIndexesTheDesignReliesOn() throws Exception {
        List<String> indexes = new ArrayList<>();
        db.read(c -> {
            ResultSet rs = c.createStatement().executeQuery("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'");
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
            return null;
        });
        assertTrue(indexes.contains("deliveries_due_idx"));
        assertTrue(indexes.contains("bounce_events_email_time_idx"));
    }
}
```


---

# PART 13 — Run, verify and explore

The commands are for **Windows PowerShell** (5.1 or 7), like your other projects. On macOS/Linux, use `curl` and `docker compose` the same way; the three `curl` equivalents are at the end of this part.

> **Honesty box.** Steps 4–12 show the response each call is **designed** to return. I verified the HTTP layer and the SQL separately, but I could not run Java and PostgreSQL together in my sandbox (see *Verification status*). Treat this part as the checklist that finishes the verification on your computer. Ids, timestamps and `nextAttemptAt` values will differ. Everything else should match; if it does not, send me the output of `docker compose logs app`.

## Step 1 — Prepare

```powershell
Set-Location 'C:\path\to\email-delivery-system'
docker version
docker compose version
```

**Expect:** client **and** server versions, plus a Compose version. If "Server" is missing, start Docker Desktop. You do **not** need Java, Maven or PostgreSQL installed for steps 1–12.

## Step 2 — Build and start

```powershell
docker compose up -d --build
```

**What it does:** builds the image (Maven downloads libraries, compiles, runs `SuppressionPolicyTest`, packs the jar — the first build takes a few minutes and needs internet); starts PostgreSQL; creates the four tables from `db/schema.sql` on the fresh volume; waits for the database to be healthy; starts the app. `-d` means "in the background."

**Expect:** the build ends successfully and Compose reports both containers started.

## Step 3 — Check that both are running

```powershell
docker compose ps
docker compose logs --tail=20 app
Invoke-RestMethod http://localhost:8080/health
```

**Expect:** `db` is `healthy`, `app` is `running`; the log contains `Email delivery system listening on port 8080`; the last command prints `status: ok`. That last call runs `SELECT 1` through the app, so it proves **app and database are connected**.

Now set up two small helpers for the rest of the steps (paste once):

```powershell
$base = 'http://localhost:8080'
function Send-Json($path, $data) {
    Invoke-RestMethod -Method Post -Uri "$base$path" -ContentType 'application/json' -Body ($data | ConvertTo-Json -Depth 5)
}
function Show-Error($script) {
    try { & $script } catch { 'HTTP ' + $_.Exception.Response.StatusCode.value__; $_.ErrorDetails.Message }
}
```

## Step 4 — A normal successful request

```powershell
$sent = Send-Json '/messages' @{ from='shop@example.com'; to=@('ann@example.com'); subject='Your receipt'; body='Thanks for your order.' }
$sent | ConvertTo-Json -Depth 5
Start-Sleep -Seconds 2
Invoke-RestMethod "$base/messages/$($sent.messageId)" | ConvertTo-Json -Depth 5
```

**Expect** (HTTP 202 for the first call; `Invoke-RestMethod` shows only the body):

```json
{ "messageId": "b6d5f6e2-…", "status": "ACCEPTED",
  "recipients": [ { "recipient": "ann@example.com", "status": "QUEUED", "detail": null } ] }
```

and, two seconds later, the delivery is `SENT` with `attempts: 1` and `detail: "250 accepted"`. `docker compose logs --tail=5 app` shows `[smtp-simulator] to=ann@example.com -> 250 accepted`. *You just saw the whole core flow: accept, queue, background send, status.*

## Step 5 — Unique feature, part 1: report a hard bounce

```powershell
Send-Json '/webhooks/bounces' @{ eventId='evt-1001'; type='HARD_BOUNCE'; email='Gone@Example.com'; detail='550 5.1.1 no such user' } | ConvertTo-Json -Compress
Invoke-RestMethod "$base/suppressions/gone@example.com" | ConvertTo-Json
```

**Expect:**

```json
{"eventId":"evt-1001","duplicate":false,"suppressed":true,"suppressionReason":"HARD_BOUNCE","softBouncesInWindow":0}
```

and the second call shows `reason: HARD_BOUNCE`, `causedByEventId: evt-1001`. Notice you typed `Gone@Example.com` and it is stored lower-case.

## Step 6 — Unique feature, part 2: checkpoint 1 (blocked at accept time)

```powershell
$m = Send-Json '/messages' @{ from='shop@example.com'; to=@('gone@example.com','fine@example.com'); subject='Promo'; body='Big sale' }
$m.recipients | Format-Table
Start-Sleep -Seconds 2
(Invoke-RestMethod "$base/messages/$($m.messageId)").deliveries | Format-Table id, recipient, status, attempts, detail
docker compose logs --tail=5 app
```

**Expect:** the request succeeds (it is still `202`); `gone@example.com` is `SUPPRESSED` with `suppressed: HARD_BOUNCE`, `fine@example.com` is `QUEUED` and then `SENT`. **The logs contain a `[smtp-simulator]` line for `fine@example.com` and none for `gone@example.com`.** That missing line is the proof.

## Step 7 — Unique feature, part 3: checkpoint 2 (blocked at dispatch time)

Run this block **in one go** (the delay is 15 seconds):

```powershell
$late = Send-Json '/messages' @{ from='shop@example.com'; to=@('late@example.com'); subject='Scheduled'; body='Hello'; sendAfterSeconds=15 }
$late.recipients | Format-Table
Send-Json '/webhooks/bounces' @{ eventId='evt-2001'; type='COMPLAINT'; email='late@example.com' } | ConvertTo-Json -Compress
Start-Sleep -Seconds 17
(Invoke-RestMethod "$base/messages/$($late.messageId)").deliveries | Format-Table id, recipient, status, detail
docker compose logs --tail=5 app
```

**Expect:** at first `late@example.com` is `QUEUED` (it was healthy when accepted); the complaint is recorded (`suppressionReason: COMPLAINT`); after the 15 seconds the delivery is **`SUPPRESSED`** with `suppressed: COMPLAINT`, and the log has `[worker] skipped late@example.com (suppressed: COMPLAINT)`. **No `[smtp-simulator]` line for `late@example.com`.** This is the case that accept-time checking alone would have got wrong.

## Step 8 — Soft bounces: three strikes

```powershell
1..3 | ForEach-Object { Send-Json '/webhooks/bounces' @{ eventId="soft-$_"; type='SOFT_BOUNCE'; email='full@example.com'; detail='452 mailbox full' } | ConvertTo-Json -Compress }
```

**Expect three lines:**

```
{"eventId":"soft-1","duplicate":false,"suppressed":false,"suppressionReason":null,"softBouncesInWindow":1}
{"eventId":"soft-2","duplicate":false,"suppressed":false,"suppressionReason":null,"softBouncesInWindow":2}
{"eventId":"soft-3","duplicate":false,"suppressed":true,"suppressionReason":"SOFT_BOUNCE_LIMIT","softBouncesInWindow":3}
```

(Event ids are unique per real event. If you run this twice, the second time every line says `duplicate:true`. Use `soft-4…` to try new ones.)

## Step 9 — The same event twice (idempotent webhook)

```powershell
Send-Json '/webhooks/bounces' @{ eventId='soft-3'; type='SOFT_BOUNCE'; email='full@example.com' } | ConvertTo-Json -Compress
```

**Expect:** `"duplicate":true`, `"softBouncesInWindow":3` (not 4), still suppressed. Nothing changed.

## Step 10 — The worker teaches the system by itself

```powershell
$h = Send-Json '/messages' @{ from='shop@example.com'; to=@('nobody@hardbounce.test'); subject='Hi'; body='Hi' }
Start-Sleep -Seconds 2
(Invoke-RestMethod "$base/messages/$($h.messageId)").deliveries | Format-Table id, recipient, status, attempts, detail
Invoke-RestMethod "$base/suppressions/nobody@hardbounce.test" | ConvertTo-Json
```

**Expect:** delivery `FAILED`, `attempts: 1`, `detail: 550 5.1.1 mailbox does not exist`; and the address is now suppressed with `reason: HARD_BOUNCE` and `causedByEventId: delivery-<number>-permanent`. No webhook was called: the worker recorded the bounce itself. Send to `nobody@hardbounce.test` again and it will be `SUPPRESSED`.

Now temporary failures with retries:

```powershell
$s = Send-Json '/messages' @{ from='shop@example.com'; to=@('full@softbounce.test'); subject='Hi'; body='Hi' }
1..5 | ForEach-Object { Start-Sleep -Seconds 2; (Invoke-RestMethod "$base/messages/$($s.messageId)").deliveries | Format-Table id, status, attempts, detail }
Show-Error { Invoke-RestMethod "$base/suppressions/full@softbounce.test" }
```

**Expect:** `status` stays `QUEUED` while `attempts` climbs 1 → 2 → 3 (retry waits are 1, 2, 4 seconds in this demo), then after about 8 seconds it becomes `FAILED` with `attempts: 4` and `detail: 452 4.2.2 mailbox is full`. The exact second varies. The last command shows `HTTP 404` with `NOT_SUPPRESSED`: **one** soft bounce is only a warning.

## Step 11 — Reproduce an important failure response

**Invalid input** (all problems in one answer):

```powershell
Show-Error { Send-Json '/messages' @{ from='nope'; to=@('bad'); subject=''; body='' } }
```

**Expect:** `HTTP 400` and `{"code":"VALIDATION_FAILED","message":"from must be a valid email address; subject must be 1 to 200 characters; body must be 1 to 100000 characters; invalid recipient: bad"}`. (This validation path I ran for real.)

**Database down:**

```powershell
docker compose stop db
Show-Error { Invoke-RestMethod "$base/health" }
docker compose logs --tail=5 app
docker compose start db
Start-Sleep -Seconds 5
Invoke-RestMethod "$base/health"
```

**Expect:** `HTTP 503` with `{"code":"DATABASE_UNAVAILABLE",…}`; log lines `[worker] delivery-worker-1 problem: …` repeating every ~2 seconds; and after the restart `status: ok` again, with workers recovered by themselves. (I verified the "no database → 503, workers keep looping" behaviour with a missing driver; stopping a real database container should behave the same way.)

## Step 12 — Inspect the rows in PostgreSQL

```powershell
docker compose exec db psql -U email -d email -c "SELECT id, recipient, status, attempts, detail FROM deliveries ORDER BY id;"
docker compose exec db psql -U email -d email -c "SELECT email, reason, caused_by_event_id FROM suppressions ORDER BY created_at;"
docker compose exec db psql -U email -d email -c "SELECT event_id, email, type FROM bounce_events ORDER BY received_at;"
```

**Expect** (shape, after the steps above): `suppressions` has `gone@example.com` (`HARD_BOUNCE`, `evt-1001`), `late@example.com` (`COMPLAINT`, `evt-2001`), `full@example.com` (`SOFT_BOUNCE_LIMIT`, `soft-3`), `nobody@hardbounce.test` (`HARD_BOUNCE`, `delivery-…-permanent`). `bounce_events` has `evt-1001`, `evt-2001`, `soft-1..3`, `delivery-…-permanent` and `delivery-…-gave-up`. Notice `soft-3` appears **once** even though you sent it twice.

## Step 13 — Optional: run the integration tests (needs Java 17+ and Maven on your computer)

These tests empty the tables, and the running app's workers would compete with them, so stop the app first:

```powershell
docker compose stop app
$env:TEST_DB_URL = 'jdbc:postgresql://localhost:5433/email'
$env:TEST_DB_USER = 'email'
$env:TEST_DB_PASSWORD = 'learning-only'
mvn test
docker compose start app
```

**Expect:** `Tests run: 16, Failures: 0, Errors: 0` (5 unit + 11 integration). If a test fails, that is valuable information; send me the test name and message.

## Step 14 — Stop

```powershell
docker compose down        # stops containers, keeps your data
docker compose down -v     # also deletes the database volume (a fresh start next time)
```

## Likely setup problems

| Symptom | Fix |
|---|---|
| `docker: command not found` / cannot connect to the daemon | Install and start Docker Desktop (Linux containers) |
| `port is already allocated` for 8080 or 5433 | Change the left number in `compose.yaml`, for example `"127.0.0.1:8081:8080"`, and use that port in `$base` |
| Build fails while downloading Maven dependencies | Check your internet connection or proxy, and run the build again |
| App exits right after start | `docker compose logs app`. Usually the database was not ready; run `docker compose up -d` again |
| I changed `db/schema.sql` and nothing changed | The schema runs only on an empty volume: `docker compose down -v`, then `up -d --build` |
| PowerShell: `curl` behaves oddly | `curl` is an alias for `Invoke-WebRequest`. Use `Invoke-RestMethod` as above, or `curl.exe` |
| `404 NOT_SUPPRESSED` from `GET /suppressions/...` | Not an error: it means the address is healthy |
| Every bounce says `duplicate:true` | You reused an `eventId`. Use a new one |

**macOS/Linux equivalents**

```bash
curl -s localhost:8080/health
curl -s -X POST localhost:8080/messages -H 'Content-Type: application/json' \
  -d '{"from":"shop@example.com","to":["ann@example.com"],"subject":"Your receipt","body":"Thanks"}'
curl -s -X POST localhost:8080/webhooks/bounces -H 'Content-Type: application/json' \
  -d '{"eventId":"evt-1001","type":"HARD_BOUNCE","email":"gone@example.com"}'
```

---

# PART 14 — Connect the design to the implementation

## 14.1 Design decision → code → how to observe it

| System design decision | Why it matters | Diagram / DB element | Code file and method | How to observe it running |
|---|---|---|---|---|
| **Suppress on hard bounce / complaint at once; soft after 3 in 7 days** *(unique feature)* | Protects sender reputation | `suppressions`, `bounce_events` | `SuppressionPolicy.decide` | Steps 5, 8 |
| **Checkpoint 1: do not queue suppressed recipients** | No wasted attempts, instant feedback | Flow 2 diagram; `findSuppressions` `ANY` query | `EmailService.send` | Step 6: `SUPPRESSED` at once, no simulator log line |
| **Checkpoint 2: re-check before sending** | Queue waits can be an hour (Part 4) | Flow 2 diagram | `DeliveryWorker.processOne` | Step 7: `[worker] skipped …` |
| **Idempotent bounce webhook** | Providers retry events | `bounce_events.event_id` PK | `EmailRepository.insertBounceEvent`; `if (firstTime)` in `EmailService.recordBounce` | Step 9: `duplicate:true`, count unchanged |
| **Per-address lock** | Concurrent soft bounces must not be miscounted | Flow 4 diagram | `EmailRepository.lockAddress` | `EmailIntegrationTest.threeSoftBounces…` (Step 13) |
| **Normalize addresses + `CHECK`** | A capital letter must not bypass the list | `CHECK (… = lower(…))` | `EmailService.normalizeOrNull` | Step 5 (`Gone@Example.com`) |
| **Worker learns from failures in the same transaction** | System improves without webhooks; no half-saved state | Part 8.7 table | `DeliveryWorker.processOne` (`markFailed` + `recordBounce`) | Step 10 |
| **Queue = `deliveries` table, accept in one transaction** | Accepted means stored and queued | ER diagram | `EmailService.send` | Step 4 |
| **`FOR UPDATE SKIP LOCKED`** | Two workers never take the same row | Part 7.7 failure 1 | `EmailRepository.claimNextDue` | `…manyWorkersNeverSendTheSameDeliveryTwice` (Step 13); `psql` test in Part 7 |
| **Partial index on queued rows** | Queue query stays fast as history grows | `deliveries_due_idx` | `db/schema.sql` | `EXPLAIN` numbers in Part 7 |
| **Retry with exponential backoff, 4 attempts** | Temporary failures heal; no hammering | `deliveries.attempts`, `next_attempt_at` | `DeliveryWorker.processOne` | Step 10 (soft path) |
| **202 Accepted** | Work happens later | Flow 1 diagram | `Api.route` | Step 4 |
| **Safe errors, 503 when DB is down** | No SQL leaks; clients know to retry | — | `Failure.fromSql`, `Api.handle` | Step 11 |
| **Rollback on crash = row back to `QUEUED`** | No lost mail (at-least-once) | Part 9.8 | `Db.inTransaction` | Reasoned, not demoed |

## 14.2 Feature traceability checklist — filled in

| Requirement | Architecture | API | Database | Java files | Runnable demo | Interview Q |
|---|---|---|---|---|---|---|
| Hard bounce / complaint suppress at once | `EmailService` + `SuppressionPolicy` (Part 5.2) | `POST /webhooks/bounces` | `bounce_events`, `suppressions` | `EmailService.recordBounce`, `SuppressionPolicy.decide` | Step 5 | U3 |
| 3 soft bounces in 7 days | same | same | `bounce_events_email_time_idx` | `EmailRepository.countRecentSoftBounces` | Step 8 | U4 |
| Block at accept (checkpoint 1) | Flow 2 | `POST /messages` → `SUPPRESSED` | `suppressions` lookup | `EmailService.send` | Step 6 | U2 |
| Block at dispatch (checkpoint 2) | Flow 2 | `GET /messages/{id}` | `suppressions` lookup | `DeliveryWorker.processOne` | Step 7 | U2, U7 |
| Duplicate event harmless | Part 5.4 | `POST /webhooks/bounces` | `event_id` PK, `ON CONFLICT` | `insertBounceEvent` | Step 9 | U5 |
| Concurrent reports counted right | Flow 4 | same | advisory lock | `lockAddress` | Integration test | U6 |
| Worker feeds the list | Part 8.7 | `GET /suppressions/{email}` | same | `DeliveryWorker` | Step 10 | U8 |

Every row has an entry in all seven columns.

## 14.3 What the project demonstrates

- A complete accept → queue → send → status path, with retries and backoff.
- The unique feature: bounce-aware suppression with two enforcement points, idempotent events, per-address locking, and worker self-learning.
- Database rules that protect correctness: `UNIQUE`, `CHECK`, foreign keys, primary keys, a partial index, `SKIP LOCKED`.
- Safe error handling, including a dead database.

## 14.4 What is only *discussed*, not implemented

Authentication and API keys; webhook signatures; message broker; cache; load balancer and several app servers; per-domain throttling; real SMTP, DKIM/SPF/DMARC; templates, attachments, tracking, unsubscribe; idempotency keys; lease-based claiming; connection pool; retention and partitioning; per-customer suppression lists; removing a suppression.

**Why they were left out:** each one is a project of its own, and each would hide the one lesson this project is meant to teach. The rule you set was "small, readable, runnable," so I kept only what the unique feature needs to be *believable*.

## 14.5 What to build next (in this order, if you want to deepen your understanding)

1. **`Idempotency-Key` on `POST /messages`.** New table `idempotency_keys (key PRIMARY KEY, message_id, request_hash)`. You will learn the "same key, different body" conflict (409) and the ambiguous-failure problem. This closes the biggest honest gap.
2. **A connection pool** (HikariCP), then **lease-based claiming** with a `SENDING` state and a reaper. You will feel the trade-off of Part 10.2B yourself.
3. **`DELETE /suppressions/{email}`** with an audit row (who, when, why). You will learn why "undo" in a safety system needs a trail.
4. **Per-domain pacing** (a token bucket per recipient domain).
5. **Per-customer suppression** (`customer_id` in the key) and a global hard-bounce list.


---

# PART 15 — Interview questions and answers

**How to use this part.** Say the **Simple answer** out loud in your own words. Read **Understand it** until the idea is clear. Then practise the **Follow-up**. Questions go from easy to hard. `Q` = general project questions, `U` = the unique feature (Bounce-Aware Suppression).

> **Coach's rule for interviews:** When an interviewer changes an assumption, do not panic and do not start over. Say: "That changes X. The part that stays the same is Y. The part I would change is Z, and the trade-off is …". Part 15.5 shows how.

---

## 15.1 Beginner level

### Q1. What is an email delivery system, and what problem does it solve?

**Simple answer:** It is a service that other apps call to send email for them. It handles the hard parts: retrying failures, tracking results, and protecting the sender's reputation.

**Understand it:** Sending one email is easy. Sending millions is hard because receiving servers fail, some addresses are dead, and providers like Gmail punish senders whose mail bounces a lot. Think of it as a post office for email.

**Follow-up — Why not just send directly from the app that needs to send?**
*Answer:* You can for a few emails. At scale you need a queue, retries, throttling and a shared view of bounces. If every app handles this alone, each one gets it wrong in a different way.

### Q2. What are the main functional requirements?

**Simple answer:** Accept a send request, deliver it in the background with retries, show the status, and stop sending to addresses that bounce or complain.

**Understand it:** In my project they are: `POST /messages`, background workers, `GET /messages/{id}`, and the suppression feature with its webhook.

**Follow-up — Which one is the unique one?**
*Answer:* Bounce-aware suppression. It is specific to email, and it teaches duplicate-safe webhooks, locking and checking at two points.

### Q3. Why does `POST /messages` return 202 and not 200?

**Simple answer:** Because we only *accepted* the email. We have not sent it yet.

**Understand it:** 200 means "done." 202 means "I accepted this and will process it later." The client then checks `GET /messages/{id}` for the result.

**Follow-up — Why not send synchronously and return the real result?**
*Answer:* Mail servers can take seconds or fail for minutes. The client's request would hang. Also, a crash in the middle would leave the client not knowing what happened. Accepting fast and sending later is the standard design.

### Q4. What is the difference between a hard bounce, a soft bounce and a complaint?

**Simple answer:** A hard bounce is permanent (the mailbox does not exist). A soft bounce is temporary (mailbox full). A complaint is when the recipient marks the email as spam.

**Understand it:** SMTP replies starting with 5 mean "never," 4 mean "try later." A hard bounce and a complaint both mean "stop now." A soft bounce gets a few chances.

**Follow-up — Why is a complaint treated as seriously as a hard bounce?**
*Answer:* Providers measure the complaint rate directly. Google, for example, asks bulk senders to stay under 0.1% and never reach 0.3% of messages reported as spam. Mailing someone who complained makes that number worse.

### Q5. Why does `SENT` not mean the email reached the inbox?

**Simple answer:** `SENT` means the receiving server accepted it. It can still bounce later or land in spam.

**Understand it:** Many bounces are reported asynchronously, after the first "250 OK." That is why bounce reports come through a webhook, separately from sending.

**Follow-up — How would a customer find out about a later bounce?**
*Answer:* Through a delivery-events API or webhook to the customer. That is future work in this project. Today they can query `GET /suppressions/{email}`.

### Q6. Why do you store one row per recipient and not one per message?

**Simple answer:** Because each recipient succeeds or fails on its own.

**Understand it:** If one message goes to two people and one address bounces, you need separate status, retry time and suppression for each. The message body is still stored once in `messages`.

**Follow-up — What does this cost?**
*Answer:* More rows. For a message with 50 recipients you get 50 delivery rows, about 200 bytes each. That is small compared with the body.

---

## 15.2 Architecture, API, database

### Q7. Walk me through the architecture and one request.

**Simple answer:** A Java API receives the request, a service validates it and saves the message and one delivery row per recipient in one transaction, and background workers later pick those rows up and send them through a mail transport. PostgreSQL holds everything.

**Understand it:** Layers: `Api` (HTTP/JSON) → `EmailService` (rules and transactions) → `EmailRepository` (SQL) → PostgreSQL. Workers read the same `deliveries` table, which is also the queue.

**Follow-up — Why is the queue a table and not Kafka?**
*Answer:* Saving the message and queueing it is then one atomic transaction, so a crash cannot leave a message stored but not queued. It is also simple to inspect. The cost is that PostgreSQL is not meant for huge queue rates, so at very large scale I would move to a real queue with an outbox.

### Q8. Why separate API, service and repository classes?

**Simple answer:** Each has one job, so each can change without breaking the others.

**Understand it:** If I change the suppression rule, I touch `SuppressionPolicy`. If I swap the database, I touch `EmailRepository`. `Api` never contains business rules.

**Follow-up — Where do transactions begin and end?**
*Answer:* In the service and the worker, not in the repository. The repository receives a `Connection`, so the caller decides which statements commit together.

### Q9. Which of your endpoints are idempotent, and why does it matter?

**Simple answer:** The GETs and the bounce webhook are idempotent. `POST /messages` is not.

**Understand it:** "Idempotent" means doing it twice has the same effect as doing it once. Webhook senders retry, so the webhook must be safe to repeat. A client that retries `POST /messages` after a timeout would send the email twice. I did not build protection for that; the fix is an `Idempotency-Key`.

**Follow-up — How would you build the idempotency key?**
*Answer:* The client sends a unique key. I store it with a unique constraint along with a hash of the request. Same key and same request returns the original response; same key and a different request returns 409. The insert of the key and the message must be one transaction.

### Q10. What database constraints did you add and why?

**Simple answer:** Unique `(message_id, recipient)`, lower-case checks on addresses, a foreign key from suppression to its event, a primary key on `event_id`, and checks on status values and lengths.

**Understand it:** The application validates, but the database is the last wall. If a bug skips validation, `CHECK (recipient = lower(recipient))` still stops a capitalised address from slipping past the suppression lookup.

**Follow-up — Why no foreign key between `deliveries.recipient` and `suppressions.email`?**
*Answer:* A suppression can exist for an address that never appeared in a delivery, for example a complaint reported to us by a provider. A foreign key would forbid that.

### Q11. Which indexes did you create?

**Simple answer:** A partial index on queued deliveries, and an index on `(email, received_at)` for soft-bounce counts.

**Understand it:** The worker only cares about `QUEUED` rows that are due. A partial index contains only those, so it stays tiny while millions of finished rows pile up. In my test with 400,040 rows, the claim query read 6 buffers and took 0.05 ms with it, versus 5,335 buffers and 31 ms without it.

**Follow-up — Why is there no index on `status` alone?**
*Answer:* Nothing queries by status alone. An index nobody uses only slows down writes.

### Q12. Walk me through your capacity estimate.

**Simple answer:** I assumed 10 million emails a day: about 116 a second on average and about 1,160 at a 10× peak. Bodies are the biggest storage cost, and the number of sends in flight at peak decides the worker design.

**Understand it:** 10,000,000 ÷ 86,400 ≈ 116. In flight = rate × time = 1,160 × 0.2 s ≈ 230. Bodies: about 20 GB a day after compression, versus about 2 GB a day for delivery rows. These are assumptions for learning, not measurements.

**Follow-up — Which number changed your design?**
*Answer:* The 72-minute drain time for a 5-million-email campaign. It proved that mail can wait in the queue for over an hour, so checking suppression only at accept time is not enough.

### Q13. Why use `Location` and a 400 with all errors listed?

**Simple answer:** `Location` tells the client where to check status. Listing every validation error saves the client from fixing problems one at a time.

**Understand it:** Both are small usability decisions. The error text never contains SQL or stack traces.

**Follow-up — Why reject unknown JSON fields?**
*Answer:* A typo like `sendAfterSecond` would otherwise be ignored silently and the client would never know their delay was not applied.

---

## 15.3 Concurrency, failure, scaling

### Q14. How do you stop two workers from sending the same email?

**Simple answer:** The claim query uses `FOR UPDATE SKIP LOCKED`, so a locked row is skipped by other workers.

**Understand it:** Worker A locks row 1. Worker B runs the same query, skips row 1 and gets row 2. In a real test with two sessions, B got its row in 0.03 seconds while A was still holding row 1.

**Follow-up — What happens if worker A crashes while holding the row?**
*Answer:* PostgreSQL ends the transaction, the lock is released, the row is still `QUEUED`, and another worker takes it.

### Q15. What happens if the app crashes in the middle of a send?

**Simple answer:** The transaction rolls back and the delivery goes back to `QUEUED`, so it is sent again. That means a duplicate is possible.

**Understand it:** If the crash happens *before* the mail server accepted the email, nothing was lost and nothing is duplicated. If it happens *after* the mail server accepted but before `COMMIT`, the email was sent but we forgot, so the retry sends it again. This is at-least-once delivery.

**Follow-up — Can you make it exactly once?**
*Answer:* Not for plain email. You would need the mail server to remember what you already told it. You can reduce the damage with a unique `Message-ID` per delivery and by shrinking the window. Most email systems prefer "maybe twice" over "maybe never."

### Q16. What if PostgreSQL is down?

**Simple answer:** The API answers 503, workers log and retry every 2 seconds, and nothing is lost because only committed messages were acknowledged.

**Understand it:** Timeouts (3 s connect, 30 s socket) keep requests from hanging. The one ambiguous case is a crash after `COMMIT` but before the response arrives: the client sees an error but the message exists. That is another reason to have idempotency keys.

**Follow-up — How would you improve availability?**
*Answer:* A standby database that can take over, a connection pool with health checks, and a circuit breaker so the API fails fast.

### Q17. How does your retry logic work?

**Simple answer:** A temporary failure puts the delivery back in the queue with a later `next_attempt_at`. The wait doubles each time, and after 4 attempts it gives up.

**Understand it:** Waits are base × 1, 2, 4. In the demo the base is 1 second; real systems would use minutes. Doubling gives a struggling server time to recover instead of being hammered.

**Follow-up — What is missing from your retry logic?**
*Answer:* Jitter (a little randomness so retries do not all arrive together) and per-domain throttling. If Gmail slows us down, our 4xx replies are counted as soft bounces, which could suppress good addresses. That is a real risk I would fix before production.

### Q18. What is your first bottleneck, and how would you confirm it?

**Simple answer:** The worker transaction that stays open during each send. I would confirm it by counting `idle in transaction` sessions and watching connection usage.

**Understand it:** At peak about 230 sends are in flight, each holding a connection and a row lock while it waits for the mail server.

**Follow-up — What is the fix?**
*Answer:* Claim with a lease in a short transaction, send with no transaction open, and record the result in a second short transaction. A reaper returns expired leases to the queue. The trade-off is more states and a wider duplicate window.

### Q19. What would you change at 100× the traffic?

**Simple answer:** Add a connection pool, switch to lease-based claiming, add per-domain throttling, partition `deliveries` by time, and eventually move the queue to a real broker.

**Understand it:** I would measure first. The order of cheap-to-expensive changes matters: a pool and leases first; a broker only when a single primary cannot handle the queue rate or I need many independent consumers.

**Follow-up — Why not start with Kafka?**
*Answer:* It adds a second system that must stay consistent with the database, and it is not needed at the size I estimated. I would use the outbox pattern when I do add it.

### Q20. What isolation level are you using and why is it enough?

**Simple answer:** `READ COMMITTED`, PostgreSQL's default. Each race is handled by a more specific tool instead.

**Understand it:** `SKIP LOCKED` for claiming, a primary key for duplicate events, and an advisory lock for counting soft bounces. `SERIALIZABLE` would also work, but it fails transactions that the app has to retry, which is more code.

**Follow-up — What would go wrong without the advisory lock?**
*Answer:* Two soft-bounce reports at once could each count "2," and nobody would notice the third.

---

## 15.4 Java, SQL, Docker

### Q21. Why plain Java and not Spring Boot?

**Simple answer:** To keep every transaction, query and route visible. Spring Boot would be a fine choice in a real service.

**Understand it:** With Spring you would use `@RestController`, `@Transactional` and `JdbcTemplate` and get the same behaviour with less code. Writing it by hand shows what those annotations do.

**Follow-up — What would you gain with Spring?**
*Answer:* Connection pooling, declarative transactions, validation annotations, health endpoints and testing support, without hand-written wiring.

### Q22. Explain `Db.inTransaction`.

**Simple answer:** It opens a connection, turns off auto-commit, runs your code, commits if it works, and rolls back if it throws.

**Understand it:** Because the repository methods take the connection as a parameter, every statement inside the lambda shares the same transaction.

**Follow-up — Why not keep one shared connection?**
*Answer:* A `Connection` is not safe to share between threads, and one shared transaction would serialise everything. A pool of connections, one per request, is the normal answer.

### Q23. Why `PreparedStatement`?

**Simple answer:** It keeps values separate from the SQL text, which stops SQL injection.

**Understand it:** Even an email address like `a'; DROP TABLE x;--@y.com` is treated as plain data, not as SQL.

**Follow-up — Is there any place you build SQL from user input?**
*Answer:* No. Delays and intervals use parameters too (`? * interval '1 second'`).

### Q24. Why a `MailTransport` interface?

**Simple answer:** So the queue logic does not depend on any particular mail server, and tests can plug in a fake.

**Understand it:** The worker only knows three outcomes: accepted, temporary failure, permanent failure. The simulator and the test transports return those. Real SMTP would be one more implementation.

**Follow-up — How is this tested?**
*Answer:* The integration test uses a transport that records recipients, so it can assert that a suppressed address was *never* contacted.

### Q25. Explain your Docker setup.

**Simple answer:** Two containers. The app image is built in two stages, so the final image has only a Java runtime and a jar. PostgreSQL loads the schema on first start, and the app waits until the database is healthy.

**Understand it:** `depends_on: condition: service_healthy` plus `pg_isready` stops the app starting before the database can accept connections. A named volume keeps data across restarts. Ports are bound to `127.0.0.1` so only your computer can reach them, because the demo has no login.

**Follow-up — Why did my schema change not apply?**
*Answer:* Scripts in `docker-entrypoint-initdb.d` run only when the data volume is empty. Use `docker compose down -v` to start fresh, or use a migration tool in a real project.

### Q26. Explain `FOR UPDATE OF d SKIP LOCKED` word by word.

**Simple answer:** Lock the chosen `deliveries` row, and skip rows that other transactions have already locked.

**Understand it:** `FOR UPDATE` locks the row until the transaction ends. `OF d` limits the lock to the `deliveries` table, not the joined `messages` row. `SKIP LOCKED` means "do not wait."

**Follow-up — What is the downside of `SKIP LOCKED`?**
*Answer:* Different transactions can see different subsets of rows, so it is for queue-like work, not for reports that need a consistent view.

---

## 15.5 Changing the assumptions (practise this)

### Q27. "Now each customer needs their own suppression list."

**Simple answer:** Add `customer_id` to `suppressions` and to the lookups, but keep hard bounces global.

**Understand it:** A hard bounce says "this mailbox does not exist," which is true for everybody. A complaint is usually about one sender, so it should not block another customer's legitimate mail. The key changes to `(customer_id, email)`, plus a global list for hard bounces.

**Follow-up — What else changes?**
*Answer:* The bounce webhook must identify which customer sent the email, so each delivery needs to carry a `customer_id`.

### Q28. "We need exactly-once delivery."

**Simple answer:** It is not achievable for email, but I can make duplicates rare and detectable.

**Understand it:** I would use a unique `Message-ID` per delivery, record intent before sending (`SENDING` state with a lease), and let downstream systems de-duplicate. I would explain the choice between at-most-once (may lose mail) and at-least-once (may duplicate), and show why a lost password reset is worse.

**Follow-up — What if the business insists on at-most-once?**
*Answer:* Mark `SENDING` before the call and never retry automatically after a crash; instead alert a human. Accept that some mail is lost.

### Q29. "Traffic is 1,000 times bigger."

**Simple answer:** Partition the work, add a real queue, run many worker groups by recipient domain, and move the suppression lookup into a cache or dedicated service.

**Understand it:** 1,000× is about 1.2 million deliveries a second at peak. One PostgreSQL primary cannot handle that as a queue. I would keep PostgreSQL (or similar) as the system of record for messages and bounce history but not as the queue.

**Follow-up — Where is the risk with a cache for suppression?**
*Answer:* A stale "not suppressed" breaks the one thing the feature promises. I would use a very short expiry, or update the cache in the same code path that writes the suppression, and still do a final authoritative check for hard bounces if needed.

### Q30. "Add per-recipient-domain throttling."

**Simple answer:** Keep a token bucket per domain (for example max N sends per second to `gmail.com`) and have workers take a token before sending.

**Understand it:** With one process, buckets can live in memory. With many workers they need shared state, or workers are partitioned by domain so each domain has one owner. Without throttling, providers answer 4xx, which my current design would count as soft bounces.

**Follow-up — What happens to a delivery that cannot get a token?**
*Answer:* Leave it `QUEUED` with a short `next_attempt_at` delay. It is not an error and must not count as a failed attempt.

### Q31. "How would you secure this?"

**Simple answer:** API keys for senders, signed webhooks for bounce events, verify sender domains, TLS everywhere, and rate limits per customer.

**Understand it:** An unauthenticated bounce webhook is dangerous: anyone could suppress any address, which is a denial-of-service on a customer's mailing list. The demo is safe only because it binds to localhost.

**Follow-up — How do signed webhooks work?**
*Answer:* The provider sends a signature (an HMAC of the body with a shared secret) and a timestamp. We recompute it and reject mismatches and old timestamps to stop replays.

---

## 15.6 The unique feature: Bounce-Aware Suppression

### U1. Why did you choose this feature?

**Simple answer:** It is specific to email, it protects sender reputation, and it teaches duplicate-safe webhooks, locking and "check at two points."

**Understand it:** I compared idempotent send and per-domain throttling. Idempotent send is a generic feature found in many systems. Throttling is hard to demonstrate without real providers and real time. Suppression is repeatable and meaningful at any scale.

**Follow-up — What would you add next?**
*Answer:* Idempotency keys on `POST /messages`, because that is the biggest honest gap in the project.

### U2. Why do you check suppression twice?

**Simple answer:** Because mail can wait in the queue, and a bounce can arrive during the wait. Only a check right before sending catches it.

**Understand it:** Checkpoint 1 (accept time) gives the client instant feedback and avoids queueing useless work. Checkpoint 2 (worker) is the safety net. My capacity numbers show a 5-million-email campaign can wait over an hour.

**Follow-up — Is checkpoint 1 not enough on its own, or checkpoint 2 on its own?**
*Answer:* Checkpoint 2 alone is *correct*. Checkpoint 1 is a convenience and an efficiency. If I could only keep one, I would keep checkpoint 2.

### U3. What are the exact rules?

**Simple answer:** Hard bounce: suppress at once. Complaint: suppress at once. Soft bounce: suppress on the third one within 7 days.

**Understand it:** Hard bounces and complaints cannot be fixed by retrying. Soft bounces (mailbox full, server busy) are often temporary, so we tolerate a few. The rule lives in `SuppressionPolicy`, a small class with no SQL, so it is easy to change and test.

**Follow-up — Why 3 and 7 days?**
*Answer:* They are policy choices, not laws of nature. Real providers tune them. I would make them configurable per customer and watch the data.

### U4. How do you count soft bounces?

**Simple answer:** I count `SOFT_BOUNCE` rows for that address in `bounce_events` from the last 7 days, using an index on `(email, received_at)`.

**Understand it:** Counting from the event log means there is only one source of truth; there is no separate counter to keep in sync.

**Follow-up — What is the downside?**
*Answer:* The count query runs on every soft bounce. It is fast with the index (0.04 ms in my test), and soft bounces are rare, so this is fine. A counter column would be faster but could drift from the log.

### U5. How do you handle the same event arriving twice?

**Simple answer:** `event_id` is the primary key of `bounce_events`. The insert uses `ON CONFLICT DO NOTHING`, and the rule only runs if a row was really inserted.

**Understand it:** `executeUpdate()` returns 1 for a new event and 0 for a repeat. On a repeat I skip the rule and return `duplicate: true`. Without this, three deliveries of one soft bounce would look like three bounces.

**Follow-up — What if the same `eventId` arrives with a different email?**
*Answer:* My code treats it as a replay and ignores the new content. A stricter design would compare the stored values and return an error if they differ.

### U6. What is the race condition, and how do you fix it?

**Simple answer:** Two soft-bounce reports for one address at the same time can both count "2" and neither suppresses. I fix it with an advisory lock keyed by the address.

**Understand it:** In `READ COMMITTED`, each transaction sees only committed rows, so neither sees the other's new event. With `pg_advisory_xact_lock`, the second transaction waits until the first commits, then counts 3. The lock is released automatically at the end of the transaction. In a real test, a second session asking for the same key waited 2.03 s, while a different key waited 0.03 s.

**Follow-up — Why not lock a row?**
*Answer:* There may be no row yet for a brand-new address. An advisory lock is a lock on a *name*, so it works even when no row exists.

### U7. What if a bounce arrives while the email is being sent?

**Simple answer:** That email goes out. Nothing can recall it. The next message to that address is suppressed.

**Understand it:** There is always a small window between "last check" and "the mail server accepts it." I keep that window small by checking inside the same transaction right before the send, but I cannot reduce it to zero.

**Follow-up — Would a lock help?**
*Answer:* No. You cannot lock something you do not know exists yet. The only real fix is to accept the tiny window.

### U8. How does the system learn from its own failures?

**Simple answer:** When the mail server permanently rejects a recipient, the worker marks the delivery `FAILED` and records a hard bounce in the same transaction. When retries run out, it records one soft bounce.

**Understand it:** The event id comes from the delivery id (`delivery-<id>-permanent`), so even a repeated attempt cannot create a second event. It reuses the exact same `recordBounce` code as the webhook.

**Follow-up — Why the same transaction?**
*Answer:* So we never end up with a delivery that says `FAILED` while the address is not suppressed, or the other way round.

### U9. Why these tables and no counter table?

**Simple answer:** `bounce_events` is the log, `suppressions` is the decision. Everything else is derived.

**Understand it:** The log lets me explain *why* an address is suppressed (`caused_by_event_id`) and audit mistakes. The `suppressions` table makes the hot question ("is this blocked?") a primary-key lookup.

**Follow-up — What if the suppressions table was lost?**
*Answer:* Hard bounces and complaints could be rebuilt from `bounce_events`, and soft ones by replaying the rule. That is a benefit of keeping the log.

### U10. Why does `GET /suppressions/{email}` return 404 for a healthy address?

**Simple answer:** Because "a suppression record for this address" does not exist, and 404 means "no such resource."

**Understand it:** Clients can treat 200 as "blocked" and 404 as "fine." An alternative design returns 200 with `{"suppressed": false}`, which also works. Pick one, document it, and keep it consistent.

**Follow-up — Why does the webhook return 200 for duplicates and not an error?**
*Answer:* The provider retried because it did not get an answer; from its point of view the right outcome is "I got it." An error would cause it to retry forever.

### U11. Which edge cases did you handle?

**Simple answer:** Capital letters, duplicate recipients, duplicate events, simultaneous events, events that arrive while mail is queued, an address that is already suppressed, and a crash between "mark failed" and "record bounce."

**Understand it:** Each one maps to a specific mechanism: normalization plus `CHECK`, `UNIQUE (message_id, recipient)`, event primary key, advisory lock, checkpoint 2, `ON CONFLICT DO NOTHING` (keeps the original reason), and one transaction.

**Follow-up — Which edge case is not handled?**
*Answer:* Removing a suppression made by mistake, and a client retrying `POST /messages`.

### U12. How do you test the feature?

**Simple answer:** A unit test for the rule, and integration tests for both checkpoints, duplicate events, concurrent soft bounces, and the worker's own bounce recording.

**Understand it:** The key assertion for checkpoint 2 is that the recording transport was **never called** for the suppressed address. That proves the mail was not sent, not merely that a status changed.

**Follow-up — What would you add?**
*Answer:* A repeated randomised test with many concurrent events and workers, and a crash-injection test that kills the worker between the send and the commit.

### U13. What are the limitations?

**Simple answer:** The list is global and permanent, there is no way to remove an address, and a bounce during a send cannot stop that send.

**Understand it:** In a product I would add an audited removal action, an optional expiry for soft-bounce suppression, and per-customer lists for complaints.

**Follow-up — Would you ever expire a hard-bounce suppression?**
*Answer:* Mailboxes can be re-created, so some providers allow re-checking after a long time, but it is risky. I would require an explicit, audited action.

### U14. How would this feature evolve at scale?

**Simple answer:** A dedicated suppression service with a cache for fast lookups, events through a stream, and per-customer rules.

**Understand it:** The idea stays the same: record events idempotently, apply the rule, and check at accept time and right before sending. The danger of a cache is a stale "not suppressed," so it needs careful invalidation.

**Follow-up — How would you keep two data centres consistent?**
*Answer:* Route all events for one address to one place (partition by address hash), and replicate the result. A short delay in replication is acceptable for soft bounces but not for hard ones, so I would make hard-bounce writes synchronous.

---

## 15.7 Mock interview walkthrough

**Interviewer: "Design an email delivery system."**

*(about 3 minutes)*

"Let me start with scope. The service accepts send requests from other applications and delivers email reliably. The core flow is: accept a request, store it, send it in the background with retries, and report status. I'll assume 10 million emails a day: about 116 a second on average and about 1,200 at peak. Bodies are the main storage cost, around 20 GB a day.

The main design choice is to answer fast and send later. `POST /messages` validates, then in one database transaction stores the message and one delivery row per recipient, and returns 202. That table is also my queue, so 'accepted' and 'queued' cannot disagree. Workers claim rows using `FOR UPDATE SKIP LOCKED`, send through a transport interface, and mark the result. Temporary failures retry with exponential backoff; after four attempts it is a failure.

The delivery guarantee is at-least-once. If a worker crashes before commit, the row goes back to the queue, which might very rarely send twice. I'd choose that over losing mail.

What makes email special is reputation. Providers punish senders whose mail bounces or gets reported as spam. So the feature I built is bounce-aware suppression: bounce and complaint events come in through a webhook, and we stop sending to those addresses."

**Interviewer: "Tell me more about the suppression feature."**

*(about 2 minutes)*

"The rule is: a hard bounce or a complaint suppresses the address immediately; soft bounces suppress on the third within seven days. There are three details I care about.

First, **events are idempotent.** The provider may retry, so `event_id` is a primary key and the insert is `ON CONFLICT DO NOTHING`. The rule only runs if the insert actually inserted a row.

Second, **concurrent events.** If two soft bounces for the same address arrive together, in READ COMMITTED both can count two and neither suppresses. I take a transaction-scoped advisory lock keyed by the address, so they run one after the other. I tested the lock with two sessions: same key waited, different key did not.

Third, **I check at two points**: when accepting, and again in the worker right before sending. Mail can sit in the queue for an hour, so checking only at accept time would send to addresses we learned about in the meantime."

**Interviewer: "What would break first, and what is the trade-off?"**

*(about 1.5 minutes)*

"The first weak spot is that my worker keeps a transaction open while it talks to the mail server. At peak I estimate about 230 sends in flight, which means about 230 open connections. I'd confirm it by watching idle-in-transaction sessions. The fix is lease-based claiming: a short transaction to claim and mark `SENDING` with an expiry, send with no transaction, then a second short transaction to record the result, plus a reaper for expired leases. The trade-off is more states and a slightly wider duplicate window, because a crash after the send but before recording would re-send after the lease expires.

I'd also add a connection pool and per-domain throttling. Without throttling, Gmail's temporary rejections would be counted as soft bounces and could wrongly suppress good addresses."

**Interviewer: "What did you not build?"**

"Authentication and signed webhooks, idempotency keys on `POST /messages` (so a client retry can send twice), a way to remove a suppression, per-customer lists, real SMTP and DKIM/SPF/DMARC, and any load testing. My capacity figures are planning assumptions, and the working project uses a simulated mail server."

---

# FINAL CONSISTENCY CHECK

| Check | Result |
|---|---|
| System design is the main focus and comes before code | **Yes.** Parts 1–11 are design; code starts in Part 12 |
| Exactly one title-specific unique feature | **Yes:** Bounce-Aware Suppression. The two rejected candidates (idempotent send, per-domain throttling) are not implemented. They appear only as discussion ("next steps", "gaps") |
| Feature is useful, simple enough, and actually implemented | **Yes:** `SuppressionPolicy`, `EmailService.recordBounce`, `EmailService.send`, `DeliveryWorker.processOne`, tables `bounce_events` and `suppressions` |
| Feature appears in requirements, architecture, APIs, schema, Java, demos, interview prep | **Yes:** see the filled traceability table in Part 14.2 |
| Diagrams match the actual files and behaviour | **Yes.** The class diagram lists the 11 real classes and methods; sequence diagrams follow `send`, `recordBounce` and `processOne`. Future-only components are labelled FUTURE |
| Every code file has an Importance / Purpose / Connections / What-to-notice explanation | **Yes** (Part 12) |
| Code comments are natural and not line-by-line | **Yes.** They explain decisions: why the check is repeated, why a lock is used, why the DB clock is used, why a pool is left out |
| Running system needs only Java, PostgreSQL/SQL and Docker | **Yes.** Jackson and the PostgreSQL driver are Java libraries inside the jar. No Redis, Kafka, frontend or cloud service |
| Sample commands and requests match the code | **Yes by inspection** (field names, paths, status codes). The HTTP layer responses and SQL were run; the Java+PostgreSQL end-to-end responses are **derived from the code, not yet run** (see Verification status) |
| Interview answers are beginner-friendly and technically correct | **Yes**, with numbers marked as assumptions or as measured in my sandbox |

**One thing to do first:** run Part 13 steps 1–7. If anything differs from what I described, send me the output of `docker compose logs app` and the command that failed.
