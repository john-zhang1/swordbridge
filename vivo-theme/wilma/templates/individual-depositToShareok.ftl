<#-- SwordBridge: "Deposit to SHAREOK" on VIVO publication pages.

     Shown when someone is logged in who may edit this page (an author editing their own publication,
     or library staff), and the page is a publication. Templates cannot test an individual's class
     (isVClass is not public), so: VIVO's infoContentEntity() plus the "cites" property (bibo:cites,
     domain bibo:Document), which VIVO offers to editors on every bibo:Document page, filled in or
     not, and on no other kind of page. Checked 2026-11-11 against articles, reports with and
     without a venue, a journal, a person, an organisation and a name-only author. "authors" is
     offered on journal pages too, and "published in" is missing from empty report pages, so
     neither works. This only decides who sees the button; SwordBridge checks again on its
     side and refuses anything that is not a bibo:Document.

     The button carries nothing but the publication URI: no secrets, no metadata. It is a plain
     link (no JavaScript needed), and the visible text is its accessible name (WCAG 2.5.3).

     Set swordBridgeUrl per environment when deploying the theme. -->
<#assign swordBridgeUrl = "http://localhost:8095">

<#if user.loggedIn && editable && individual.infoContentEntity()>
    <#assign shareokCites = propertyGroups.getProperty("http://purl.org/ontology/bibo/cites")!>
    <#if shareokCites?has_content>
        ${stylesheets.add('<link rel="stylesheet" href="${urls.theme}/css/depositToShareok.css" />')}
        <div class="deposit-to-shareok">
            <a class="deposit-to-shareok__button"
               href="${swordBridgeUrl}/deposit/start?publication=${individual.uri?url('UTF-8')}">Deposit to SHAREOK</a>
            <p class="deposit-to-shareok__hint">Add the full text to SHAREOK, the University of Oklahoma repository.</p>
        </div>
    </#if>
</#if>
