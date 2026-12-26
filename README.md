ServiceNow Data Store for Fess
[![Java CI with Maven](https://github.com/codelibs/fess-ds-servicenow/actions/workflows/maven.yml/badge.svg)](https://github.com/codelibs/fess-ds-servicenow/actions/workflows/maven.yml)
==========================

> **Experimental.** This plugin is new, and its parameters and behaviour may change. Try it, and if
> something does not work as you expect, or a feature is missing, please report it or request it in
> [Issues](https://github.com/codelibs/fess-ds-servicenow/issues).

## Overview

ServiceNow Data Store is an extension for Fess Data Store Crawling. It indexes the published articles
of ServiceNow knowledge bases, and can limit each document to the users who may read it according to
the user criteria of ServiceNow.

It needs Fess 15.11 or later: an older Fess removes the documents of earlier crawls when a crawl
fails.

**Do not use it where custom access controls (ACLs), business rules, IP or SSO restrictions, or custom
fields of user criteria restrict knowledge further than the user criteria do.** They cannot be seen
through the API, so the documents could be found by people who cannot read the articles in ServiceNow.
The same applies to a domain-separated instance, unless the integration user sees all domains.

## Installation

There is no released version yet. Build the jar with `mvn package`, place it in
`$FESS_HOME/app/WEB-INF/plugin` (`/usr/share/fess/app/WEB-INF/plugin` for a package install) and
restart Fess.

## ServiceNow Setup

The plugin reads the Table API with an OAuth client credentials token.

1. Set the system property `glide.oauth.inbound.client.credential.grant_type.enabled` to `true`.
2. Create an OAuth API endpoint for external clients (Application Registry), and set its **OAuth
   Application User** to the integration user below. Take its client ID and client secret.
3. If you use REST API Auth Scopes, give the client a scope which covers the Table API.

### Integration user

Use a user of its own, with a custom role which grants **read** access, and nothing else, to these
tables and the fields of them:

| Table | Needed |
| --- | --- |
| `kb_knowledge_base`, `kb_knowledge` | Always. |
| `kb_uc_can_read_mtom`, `kb_uc_cannot_read_mtom`, `kb_uc_cannot_contribute_mtom`, `user_criteria` | For `servicenow.roles`. |
| `sys_user`, `sys_user_group`, `sys_user_grmember`, `sys_user_role`, `sys_user_has_role` | For `servicenow.roles`. |
| `sys_properties` (`glide.knowman.block_access_with_no_user_criteria`) | For `servicenow.roles`. Without it, a knowledge base with no "Can Read" criterion is treated as closed. |
| `m2m_kb_knowledge_to_block` | For `servicenow.roles`, when knowledge blocks are active. |

The integration user **must also be able to read every published article** of the crawled knowledge
bases, for example as a member of their "Can Read". (`knowledge_admin` does this too, but it grants
write access.)

**The integration user must see every row of these tables.** The crawl fails when it notices a missing
record or field, but rows which ServiceNow filters out before the query (before-query business rules,
domain separation, data filtration) cannot be noticed, and a hidden "Cannot Read" row or group
membership would widen access.

## Crawling Setting

Create the configuration under Crawler > Data Store, with `ServiceNowDataStore` as the handler name.

Parameter:

```
url=https://instance.example.com
client_id=<client ID>
client_secret=<client secret>
user_name=email
```

Script:

```
url=servicenow.url
title=servicenow.title
content=servicenow.content
digest=servicenow.content
last_modified=servicenow.updated
role=servicenow.roles
```

For `user_name`, choose a field whose value equals the login name in Fess and which users cannot edit
themselves. After the first crawl, search as a user who is denied an article and as one who is allowed
to read it, and compare the results with ServiceNow.

### Script fields

| Field | Description |
| --- | --- |
| `servicenow.url` | The article on ServiceNow (`kb_view.do`). |
| `servicenow.title` | The short description. |
| `servicenow.content` | The text of the HTML body, or the wiki text as written. |
| `servicenow.number` | The article number. |
| `servicenow.knowledge_base` | The title of the knowledge base. |
| `servicenow.language` | The language of the article. |
| `servicenow.created`, `servicenow.updated`, `servicenow.valid_to` | Dates. |
| `servicenow.roles` | The roles of those who may see the document; see [Permissions](#permissions). |

## Parameters

| Parameter | Description | Default |
| --- | --- | --- |
| `url` | The URL of the instance. It is also the base of the document URLs. | |
| `client_id`, `client_secret` | The OAuth client. `client_secret` is not visible to scripts, and Fess encrypts it. | |
| `knowledge_bases` | Comma-separated `sys_id` values of knowledge bases. Empty means every active one. | |
| `user_name` | The ServiceNow field which names a Fess user: `user_name` or `email`. Required when a script uses `servicenow.roles`. | |
| `default_permissions` | Permissions such as `{role}admin`, added to `servicenow.roles`. | |
| `public_permissions` | Permissions of the articles which are open to everyone in ServiceNow, such as `{role}guest`. | |
| `max_retry_count` | Retries of a failed request. | `3` |
| `connection_timeout`, `read_timeout` | Milliseconds. | `10000`, `30000` |

## What is indexed

One document for each article which is published, active, in an active knowledge base, and whose
"Valid to" date is today (UTC) or later. ServiceNow hides an article without that date from search, so
it is not indexed either. Attachments, comments, the fields of article templates and knowledge blocks
are not indexed.

## Permissions

The plugin offers who may see a document as `servicenow.roles`, and the script decides whether to use
it:

```
role=servicenow.roles
```

`servicenow.roles` holds:

- the users who may read the article (see below);
- `default_permissions`;
- the **Permissions** field of the data config;
- `public_permissions`, only for an article which is open to everyone.

There are no group roles: groups and ServiceNow roles are expanded to their users. An article for
which this names no user, and no `default_permissions` or `public_permissions`, **is not indexed**.

**Remove `{role}guest` from the Permissions field.** A new data config has it by default, and it is
added to `servicenow.roles` like the rest of the field, so restricted articles are searchable by
everyone until it is removed. A crawl logs a warning when the field or `default_permissions` holds a
guest role.

Without a script value which refers to `servicenow.roles`, a document has just the **Permissions**
field: no user criteria are read, and every published article is indexed, including those which
ServiceNow restricts.

### Who may read

The readers are the active users, not locked out, who are in the "Can Read" criteria of the knowledge
base and of the article (each where there is one), and in none of the "Cannot Read" criteria of either
or the "Cannot Contribute" criteria of the knowledge base.

| Criteria list | Evaluated conditions |
| --- | --- |
| Can Read | Users; groups (direct members of active groups); roles (except elevated privilege roles). An inactive criterion grants nothing. |
| Cannot Read, Cannot Contribute | Users; groups with their child groups. Inactive criteria and groups count as well. |

A knowledge base without a "Can Read" criterion is open to everyone only when
`glide.knowman.block_access_with_no_user_criteria` is `false`. Its articles without "Can Read"
criteria get `public_permissions`, **your statement that everyone it names may read them**. Without it,
they are found by `default_permissions` only, or not indexed.

`{role}guest` reaches anonymous searches only: a signed-in Fess user does not have the guest role. To
show open articles to signed-in users as well, add a permission they all have, such as
`{role}guest,{group}staff`.

### What is left out

What cannot be evaluated outside ServiceNow is left out with a warning in the crawler log, and the
crawl succeeds. A knowledge base or an article is skipped when:

- a criterion has a condition on company, location or department, is scripted or advanced, has no
  condition, or has "Match All" with conditions of several kinds;
- a "Can Read" criterion has "Match All" with several values in one condition (in a "Cannot Read" or
  "Cannot Contribute" criterion, each of the values denies);
- a "Cannot Read" or "Cannot Contribute" criterion has a condition on roles;
- it belongs to a domain other than global.

An article is also skipped when:

- its "Roles" field is filled;
- it has, or has had, knowledge blocks;
- it is open to everyone but a criterion denies some users.

Contributors, owners, managers, knowledge administrators and ownership groups of a knowledge base, and
administrators, are not added. Use `default_permissions` for them.

### User names

`user_name` says which name of a ServiceNow user matches the name Fess knows. Names keep their case. A
name which several accounts have, ignoring case, is granted only when all of them are readers. The name
`guest` and names with a backslash are never granted.

## Failures and revocation

Every crawl reads everything. When it notices that a knowledge base, a listing, a page, a field or a
record which is referred to (such as the user of a group membership) cannot be read, or a document
cannot be indexed, the crawl fails, so Fess keeps the documents of the previous crawls. Rows which
ServiceNow filters out before the query are not noticed; see [Integration user](#integration-user). The crawler job still ends as
`ok`; see the failure URLs and the crawler log. A request which ServiceNow throttles is repeated after
the time it asks for.

When a script uses `servicenow.roles`, `keep_expires_docs=false` is set unless the data config sets it,
so a crawl which succeeds removes the documents which were not read, including those with the roles of
a user whose access was revoked. A change of a membership takes effect at the next successful crawl.
**While crawls fail, the earlier documents and their roles stay searchable until they expire** (the
cleanup period, 3 days by default), so watch the failure URLs.

## Limitations

- No incremental crawl.
- A large audience means a long list of roles on every document of it.
- Records added or deleted while a table is being read can make that crawl fail.
