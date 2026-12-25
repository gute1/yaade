# Collections from Git

A collection can live in a folder of a git repository, next to the code it tests. The
repository is the source of truth: Yaade reads the folder, and never writes to it. In
Yaade the collection is read-only. You can still change a request or a script there and
run it to try something out, but the change is not saved.

Yaade downloads only the connected folder of the newest commit, not the whole repository.

## Connect a repository

1. In GitLab, create a deploy token for the project with the `read_repository` scope.
2. In Yaade, click **New collection from git** at the top of the sidebar.
3. Enter the repository URL (http or https), the branch, the folder that holds
   `collection.json`, and the user name and token of the deploy token.
4. If the dialog lists missing secrets, set them in the **Environments** tab.

The token is stored on the server and is never shown again. If you change the repository
URL you have to enter it again.

If a sync fails, the collection stays as it was after the last good sync. The reason is
shown in the **Git Connection** dialog of the collection.

## Move an existing collection to git

1. Open the menu of the collection and choose **Export as Files**.
2. Read `EXPORT-NOTES.md` in the zip file. It lists what needs your attention, for example
   passwords that were left out of the files.
3. Commit the other files to the repository without renaming them.
4. Open the menu of the same collection again and choose **Connect to Git**.

The ids of requests and scripts, the secrets and the results are kept, so scripts and CI
jobs that use the ids keep working. If a file is missing for something in the collection,
connecting is refused and nothing is deleted.

## Files

A folder is a collection, and a folder inside it is a sub-collection.

```text
tests/api/
  collection.json            required in the top folder, optional in the others
  health.request.json        a request
  auth/
    login.request.json
    login-works.script.js    a job script
    login-works.script.json  optional: its name, description and schedule
```

Other files are ignored. An unknown key in one of these files is an error, so a typing
mistake does not go unnoticed.

### collection.json

```json
{
  "name": "Product tests",
  "headers": [{ "key": "Accept", "value": "application/json", "isEnabled": true }],
  "envs": {
    "dev": {
      "data": { "baseUrl": "http://192.168.1.10:8080" },
      "secretKeys": ["apiKey"]
    }
  }
}
```

All keys: `name`, `description`, `rank`, `headers`, `auth`, `requestScript`,
`responseScript`, `settings`, `envs`.

An environment has `data`, `secretKeys`, `proxy` and `parentEnvName`. The values in `data`
must be strings. `proxy` is `server` unless you set it.

### name.request.json

```json
{
  "name": "Login",
  "method": "POST",
  "uri": "${baseUrl}/login",
  "headers": [{ "key": "X-Api-Key", "value": "$S{apiKey}", "isEnabled": true }],
  "contentType": "application/json",
  "body": { "user": "test" }
}
```

All keys: `type` (`REST` or `WS`), `name`, `description`, `rank`, `method`, `uri`, `params`,
`headers`, `auth`, `contentType`, `body`, `formDataBody`, `message`, `requestScript`,
`responseScript`. `body` can be JSON or a string.

### name.script.js and name.script.json

The `.js` file is the code of the job script. The optional `.json` file next to it can have
`name`, `description`, `rank`, `cronExpression`, `enabled`, `selectedEnvName` and
`storeMaxResults`. A schedule only runs when `enabled` is `true`.

Inside a script, use the path of a request instead of its id:

```javascript
// auth/login-works.script.js
const res = await exec("login", env.name)          // auth/login.request.json
const health = await exec("/health", env.name)     // from the top of the connected folder
const other = await exec("../health", env.name)    // relative to the script
```

### Order

Items are sorted by file name. Set `rank` (a whole number) to change that.

::: warning
An item is recognized by its path. Renaming or moving a file is the same as deleting it and
adding a new one: it gets a new id, and a script loses its results.
:::

## Secrets

Secrets are never read from the repository. List the names under `secretKeys` and set the
values in Yaade, in the **Environments** tab. A sync does not change them. Variables that
scripts create with `env.set` are kept as well, but a variable that is defined in
`collection.json` is set back to the value in the file whenever the files change.

## Sync

Click **Sync Now** in the **Git Connection** dialog, or let GitLab start a sync on every
push:

1. Open the **Git Connection** dialog and copy the webhook URL and the secret. The secret is
   only shown when it is created. You can create a new one at any time.
2. In the GitLab project, open **Settings > Webhooks** and add a webhook with that URL and
   secret token, and the trigger **Push events**.
3. If GitLab answers that the URL is blocked, an administrator has to allow it: **Admin >
   Settings > Network > Outbound requests**, and allow the address of the Yaade server.

Pushes to other branches, and pushes that do not change the folder, change nothing.

A CI job can also start the sync, for example right before it runs a script:

```sh
curl --fail -X POST -H "X-Gitlab-Token: $YAADE_WEBHOOK_SECRET" \
  "$YAADE_URL/api/git-sources/1/webhook"
```

The answer (HTTP 202) comes before the sync is finished.

### Sync and running scripts

A sync is never applied while a script is running. It waits until the running scripts are
finished, and scripts that start in the meantime wait for the sync. So one run always sees
one version of the files, from its first request to its last. This does not hold for two
separate runs: a sync can be applied between them.

## Disconnect

**Disconnect** in the **Git Connection** dialog turns the collection into a regular one that
can be edited in Yaade. Nothing is deleted, and nothing changes in the repository.
