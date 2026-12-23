# Connecting a DSpace repository

The repository the service deposits to is a **target profile** (one YAML file in
`config/targets/`); one repository per deployment. Steps 1–5 are done on the DSpace side by its
administrator, steps 6–9 on SwordBridge.

The repository must run **DSpace 9.2**. The adapter is built around 9.2's measured behaviour (see the
README, "DSpace 9.2 behaviour").

## On the DSpace side

### 1. Turn on SWORD v2 with On-Behalf-Of

In `local.cfg`, then restart Tomcat:

```properties
swordv2-server.enabled = true
swordv2-server.on-behalf-of.enable = true
swordv2-server.verbose-description.receipt.enable = true
# no SWORD bundle copy, and the Atom statement stays valid XML
swordv2-server.keep-original-package = false
```

Make sure the directory `upload.temp.dir` points to exists and is writable by Tomcat (default
`${dspace.dir}/upload`). Without it, **every file upload fails with a 500**.

### 2. Map the fields the service sends

The service sends Dublin Core terms. DSpace maps most of them by default
(`config/modules/swordv2-server.cfg`). Check these against **your** metadata registry:

| Term the service sends | DSpace default | Set it when |
|---|---|---|
| `identifier` (the DOI, alone) | `dc.identifier` | your DOIs live elsewhere: SHAREOK uses `dc.identifier.doi` |
| `volume`, `issue` | *none: dropped* | always, to a field that exists, e.g. `publicationvolume.volumeNumber`, `publicationissue.issueNumber` |
| `pageStart`, `pageEnd` | *none: dropped* | always, e.g. `oaire.citation.startPage`, `oaire.citation.endPage` |

```properties
swordv2-server.simpledc.identifier = dc.identifier.doi
swordv2-server.simpledc.volume = publicationvolume.volumeNumber
swordv2-server.simpledc.issue = publicationissue.issueNumber
swordv2-server.simpledc.pageStart = oaire.citation.startPage
swordv2-server.simpledc.pageEnd = oaire.citation.endPage
```

The crosswalk must send nothing else as `identifier`. If your repository needs different DC terms
altogether, copy `src/main/resources/crosswalks/dspace-dc.yaml` and name the copy in the profile.

### 3. Create the service account

Create an EPerson that can log in with a password, for example `vivo-deposit@your.edu`. This is
the one credential the service holds.

* **Add it to the submitter group of every collection that may receive VIVO deposits.** DSpace
  lists a collection to a depositor only when *both* the depositor and the service account may
  submit there (On-Behalf-Of needs both). Without this, people see no collections.
* Don't make it an administrator. It needs only submit rights, and reviewers still approve every
  item.

### 4. Optional: a fallback account

For researchers who have no account in your repository, or no collection they may submit to,
create a second EPerson, for example `vivo-fallback@your.edu`, and add it to the submitter groups
too. The researcher's name, ORCID and email are written into the item's `dc.description.provenance`.
Without a fallback account, those researchers are told to contact the library.

### 5. Make sure reviewers see the deposits

Deposits go into the collection's submission workflow. If a collection has no reviewers, items are
archived straight away. That's allowed, but it skips the review step the service assumes. If
deposits carry embargoes, check that an embargo survives the reviewer's approval on your version: on
SHAREOK's 9.2, workflow items needed the collection's default policies in place first, or approval
dropped the embargo.

## On SwordBridge

### 6. Store the service account's password

Use one of these credential references, both read at deposit time and never written anywhere:

* `env:YOURREPO_SWORD`: the environment variables `YOURREPO_SWORD_USERNAME` and
  `YOURREPO_SWORD_PASSWORD`. Use this with systemd, Docker or Kubernetes secrets, or a Vault agent.
* `file:/etc/swordbridge/yourrepo.env`: a `USERNAME=…` / `PASSWORD=…` file, mode 600. For a
  Kubernetes secret mounted as a file, set `defaultMode: 0400`, because the service refuses
  group- or world-readable files.

### 7. Write the target profile

`config/targets/yourrepo.yaml`:

```yaml
id: yourrepo                     # stable: stored with every deposit and in depositor ids
adapter: dspace-swordv2
serviceDocument: https://repo.your.edu/server/swordv2/servicedocument
credentialRef: env:YOURREPO_SWORD
onBehalfOf: true
packaging:
  entry: atom-dcterms
  media: http://purl.org/net/sword/package/Binary
maxFileSizeMb: 512
collections:
  default: https://repo.your.edu/server/swordv2/collection/123456789/2
crosswalk: dspace-dc
requestTimeout: PT180S           # generous: DSpace authenticates every SWORD call (LDAP can be slow)
restApi: https://repo.your.edu/server/api   # sign-in and the DOI duplicate check
itemUrlBase: https://hdl.handle.net/        # how people get a link to an item
name: Your Repository            # shown on every page
description: the University of Somewhere's institutional repository   # help page; optional
metadataOnly: false              # true if the repository accepts deposits without files
fallbackLogin: vivo-fallback@your.edu       # step 4; optional
```

Keep exactly one profile in `config/targets/`: one repository per deployment is the supported setup.

### 8. Point VIVO at it

The "Deposit to …" button (`vivo-theme/`) links to `/deposit/start?publication=<VIVO URI>`. The
VIVO write-back labels its link "Full text in <name>", unless `deposit.vivo.link-label` is set.

### 9. Verify before people use it

1. **Service account:** `curl -u 'vivo-deposit@your.edu' https://repo.your.edu/server/swordv2/servicedocument`
   lists the collections it may submit to. DSpace 9.2 answers a wrong password with **403**, not 401.
   Once the service runs, a credential DSpace refuses pauses the target and logs an `ALERT`.
2. **Sign-in:** sign in on `/deposit/login` with a real researcher account. A wrong password must
   say so; DSpace being down must say *that*.
3. **One test deposit** into a test collection with a reviewer: submit, approve it in DSpace, and
   wait for the status poll (15 minutes) to show *Published* with a handle. Check the stored
   metadata in DSpace itself, not the SWORD receipt, which keeps one value per term: all authors,
   DOI in the right field, volume/issue/pages present.
4. **DOI check:** start a deposit of a publication whose DOI is already in the repository. It must
   be refused with a link to the existing item.
5. **Fallback** (if configured): deposit as an account with no collection, then check the provenance
   note on the item.
