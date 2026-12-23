# SwordBridge runbook

For library staff and operators: what the service's alerts ask you to do. Every action on the staff page is recorded in the
audit trail under your name.

**Who is staff:** the repository accounts listed in `deposit.authorization.staff-logins`. A staff
member sees **Staff** in the header, which opens `/deposit/staff`. On any deposit's status page,
staff also see a **For library staff** section: depositor, last error, Edit-IRI, full history, and
**Try again now** when the deposit has failed.

Everything here is also in the API, for scripts (HTTP Basic plus the `X-CSRF-TOKEN` header from
`GET /api/csrf`):

| Action | Call |
|---|---|
| Overview | `GET /api/staff/overview` |
| Pause / resume a repository | `POST /api/targets/{id}/pause` `{"reason": "…"}` / `POST /api/targets/{id}/resume` |
| A repository's pause history | `GET /api/targets/{id}/history` |
| Retry a failed deposit | `POST /api/deposits/{id}/retry` |
| Continue a stuck deposit | `POST /api/deposits/{id}/continue` |
| Put a wrongly returned deposit back in review | `POST /api/deposits/{id}/reopen` |
| A deposit's history | `GET /api/deposits/{id}/history` |

Non-staff get 403.

## Where problems show up

* **Alerts** from `ops/prometheus/swordbridge.rules.yml`; each links its section here.
* **Log lines starting `ALERT`:** forward these to whoever is on call.
  * `ALERT target … paused`: see "A repository is paused"
  * `ALERT VIVO write-back refused`: see "Reconciling handles"
  * `ALERT the designated fallback account … cannot deposit`: see "Fallback account broken"
  * `ALERT …` from `AuditTrailGuard` at startup: the database role setup is wrong (README
    "Database roles")
* **The staff page:** repositories (running or paused), deposits by state, and three lists:
  * failed and needing a person
  * stuck part-way through sending
  * waiting to retry

## A repository is paused

A paused repository gets no calls at all. Nothing is sent, and nothing is retried or polled.
Drafts can still be edited, but can't be submitted. The service pauses a repository by itself when
the repository refuses its credentials or configuration (on DSpace 9.2, a 403 for the SWORD
account). The reason is on the staff page.

1. Read the reason. It's usually one of these:
   * the service account's password changed, or the account was disabled
   * the account lost its submit rights on the collections
   * SWORD v2 was turned off on the DSpace side
2. Fix the cause (`docs/connecting-a-dspace.md` steps 1–6). Verify with a service-document call
   as the service account:
   `curl -u '<account>' https://<dspace>/server/swordv2/servicedocument`.
3. **Resume deposits** on the staff page. Deposits waiting to retry become due at once and go out
   within a minute. A deposit that used up its attempts while the repository was refusing it is
   now under "Failed: needs a person". Try each one again.

If the repository refuses again, it pauses again.

## Pausing deliberately

Pause before DSpace maintenance, before rotating the service account's password, or whenever
deposits should stop. On the staff page, give a reason under the repository and choose **Pause
deposits**. Depositors who submit meanwhile are told deposits are paused, and their drafts are
kept. Resume when you're done.

## Rotating the DSpace and VIVO secrets

Rotate every 90 days, and at once after a suspected leak.

1. **Pause** the repository (for the DSpace account). For a VIVO account you don't need to:
   failed VIVO reads and links are retried by themselves.
2. Set the new password on the account. For DSpace, use the EPerson in the admin UI or the CLI.
   The running DSpace webapp may keep the old hash until Tomcat restarts.
3. Update the secret the credential reference points to (`env:` and `file:` references are read
   on every call).
4. Verify with a service-document call (DSpace) or a SPARQL query (VIVO), then **resume**.

## Re-driving a failed deposit

* **Failed: needs a person** (FAILED_PERMANENT) means the service stopped trying. Open the deposit and read **Last error**, which is what
  the repository answered:
  * **PERMANENT** (e.g. 400, 413): the request itself was refused. Fix the cause first: metadata
    the repository rejects, a file over its size limit, or a collection that no longer exists. Some
    of these need the depositor to change the draft. A failed deposit can't be edited, so withdraw
    it and ask them to deposit again.
  * **RETRYABLE / AMBIGUOUS** that ran out of attempts: the repository was down or slow for hours.
    Check it's back, then try again.
  * **CONFIGURATION**: the repository was also paused. See "A repository is paused".
* **Try again** (staff page) or **Try again now** (status page) restarts from the last step that
  succeeded, so nothing already in the repository is created twice. If the first attempt's outcome
  was unknown, the service first looks for the item it may have created (by its Slug) and reuses it.
* **Waiting to retry** (FAILED_RETRYABLE) deposits are retried by themselves on a back-off of 1m,
  5m, 30m, then 2h. **Try again** sends one now.

Retrying is refused while the deposit's repository is paused.

## A deposit is stuck part-way through sending

The service stopped in the middle of a send, so the deposit neither finished nor failed. **The
worker resumes these by itself**: once a deposit has sat in ENTRY_CREATED or FILES_SENT (or in
VALIDATED after its entry was attempted) for `deposit.worker.lease` (10 minutes) with nobody
sending it, the worker records a failed attempt ("sending stopped … without finishing or
failing") and retries it like any failure: it checks the repository first, so nothing is created
or sent twice, and after `deposit.max-attempts` it goes to "Failed: needs a person".

So this list should normally be empty. A deposit that is still there after
`deposit.operations.stuck-after` (default 1 hour) means the worker is not running
(`deposit.worker.enabled`), or the deposit's repository is paused. Then, by hand:

1. Optional: look at the item in DSpace (the Edit-IRI is on the status page). It's an
   in-progress workspace item.
2. **Continue sending** picks up from the step it stopped at. Files already sent aren't sent again.

It's refused for a deposit changed more recently than `stuck-after`, because a worker may still be
sending it.

## Withdrawing a workspace item

* **Before submission** (draft, or failed while sending): open the deposit and use **Withdraw this
  deposit**. Staff can do this for anyone's deposit. The service deletes the in-progress item from
  the repository and releases the publication and DOI, so they can be deposited again.
* **After submission**, the item is in the repository's review workflow and the service can't
  withdraw it. A reviewer rejects it or deletes it in DSpace. The service sees that at the next status
  poll (every 15 minutes) and confirms it at the poll after: only then does it mark the deposit
  returned (REJECTED). So a rejection shows up 15 to 30 minutes later.

## A deposit was marked returned by mistake

The service never rejects on one answer. The repository must report the item as returned to the
workspace, or as deleted, on two polls `deposit.rejection-confirm-after` apart (default: the poll
interval). The first sighting is in the deposit's history as `rejection seen: unconfirmed`. A "not
found" also counts only while the repository's SWORD service document answers, so a DSpace that is
restarting, or has SWORD switched off, rejects nothing: those polls fail and are tried again.

If a deposit was still marked returned wrongly (for example the item was moved back into review
by hand in DSpace):

1. Open the deposit's status page as staff and use **Put back in review** (API:
   `POST /api/deposits/{id}/reopen`).
2. The service asks the repository first. It only changes the deposit if the item is in review or
   published there; a published one becomes "Published" at once.
3. It is refused if the publication or DOI has been deposited again since; withdraw that deposit
   first.
4. The depositor saw it as "Not published" meanwhile, so tell them.

## A draft was withdrawn automatically

Drafts untouched for `deposit.drafts.expire-after` (90 days) are withdrawn by the worker (README
"Files and drafts"). The history shows `expire draft: … -> WITHDRAWN`. It cannot be undone, and nothing needs undoing in the repository:
the depositor (or a co-author) starts again from the publication's page in VIVO, which fills in
the details again. Uploaded files are gone and must be uploaded again.

To release a draft sooner, for a co-author who is waiting, withdraw it by hand as in "Withdrawing
a workspace item".

## Reconciling handles

Once DSpace archives an item, the service records its handle (ARCHIVED) and writes the link into
the VIVO publication (LINKED).

* **Stays ARCHIVED:** VIVO wasn't reachable, or refused the write-back
  (`ALERT VIVO write-back refused`). Then the write-back account needs USE_SPARQL_UPDATE_API, or
  its credential is wrong. The worker keeps retrying; once VIVO accepts the write, the deposit
  moves to LINKED by itself.
* **Never linked on purpose:** the deposit didn't come from a VIVO publication, or VIVO no longer
  has it. The history shows `link in VIVO … skipped` with the reason.
* **Linking is safe to repeat.** A VIVO page that already links to the same handle (even by hand)
  counts as done.
* **The handle is on the status page** ("It is available at …"), and in the history (`archived`).

## Fallback account broken

`ALERT the designated fallback account … cannot deposit to any collection` means researchers
without a repository account currently can't deposit, and are told to contact the library. In
DSpace, give the fallback account (the target profile's `fallbackLogin`) submit rights on the
collections it should use.

## Responding to a suspected credential leak

1. **Pause** the repository on the staff page.
2. **Rotate** the leaked secret (above). Rotate the VIVO accounts too if they may be affected.
3. **Review what the account did** in the suspect window. Every deposit the service made is in its
   audit trail:
   ```sql
   SELECT created_at, deposit_id, target_id, actor, action, from_state, to_state, outcome, detail
   FROM deposit_event WHERE created_at BETWEEN '<from>' AND '<to>' ORDER BY id;
   SELECT id, edit_iri, depositor_login, state, created_at FROM deposit
   WHERE created_at BETWEEN '<from>' AND '<to>';
   ```
4. **Compare with DSpace.** List what the SWORD account did in DSpace's logs for the same window:
   `grep` `dspace.log` for the SWORD v2 requests from the account. Anything there with no matching
   `edit_iri` above wasn't made by this service. Withdraw or delete those items in DSpace.
5. **Resume** once the new secret is in place and verified.

The audit trail can't be changed by the service's own database role (README "Database roles"),
so it's a reliable record even if the service host was compromised. The database owner role could
still truncate it, so also check the database server's own logs.
