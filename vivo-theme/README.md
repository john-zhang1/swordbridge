# "Deposit to SHAREOK" button for VIVO

A theme overlay for VIVO 1.16's `wilma` theme. It adds a **Deposit to SHAREOK** button to
publication pages, linking to SwordBridge's wizard with the publication's URI. It needs no
VIVO Java changes, and makes no JavaScript or API calls.

| File | Change |
|---|---|
| `wilma/templates/individual.ftl` | VIVO 1.16's `templates/freemarker/body/individual/individual.ftl` plus **two lines** (an include in the pre-header slot, next to the Altmetric and PlumX badges) |
| `wilma/templates/individual-depositToShareok.ftl` | the button; **set `swordBridgeUrl`** for the environment |
| `wilma/css/depositToShareok.css` | its styles |

**Install:** copy the three files into the deployed webapp's `themes/wilma/` (keep the paths) and
restart VIVO. A theme template overrides the core one of the same name. After a VIVO upgrade, re-apply the two
lines to that version's `individual.ftl`.

**Who sees it:** someone logged in who may edit the page (`editable`: an author editing their own
publication, or library staff), on a publication page. Templates can't test an individual's
class (`isVClass` isn't public), so a publication page is detected as VIVO's `infoContentEntity()`
plus an offered `bibo:cites` property (domain `bibo:Document`):

| Page | Button |
|---|---|
| article | shown |
| report with a venue | shown |
| report without a venue | shown |
| journal | not shown |
| person | not shown |
| organisation | not shown |
| name-only author | not shown |
| any page, logged out | not shown |

("authors" is offered on journal pages too, and "published in" is missing from empty report
pages.) Visibility is only a convenience: SwordBridge refuses anything that isn't a
`bibo:Document` and checks authorship itself.

**Accessibility:**
* a plain link whose visible text is its accessible name
* a 46 px tall target
* a 3 px focus outline
* works in forced colours
