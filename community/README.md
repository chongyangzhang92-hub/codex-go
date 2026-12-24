# codex go Community

A single-process community for publishing apps, skills, tools, designs, workflows and other work. It has an independent username/password database, private drafts and bookmarks, public version history, downloads, search, comments, reactions and local moderation. The client includes Chinese and English, light and dark modes and Android browser navigation. No external assets, production account credentials, analytics or seeded posts are used.

## Local preview

Run in this directory with Node.js 24.14 or a compatible newer runtime with node:sqlite. No package installation is required. Node may display an experimental SQLite warning.

```sh
node --test test/*.test.mjs
node server.mjs
```

Open http://127.0.0.1:41738/?lang=zh or http://127.0.0.1:41738/?lang=en in a browser. On an authorized Android test device, use `adb reverse tcp:41738 tcp:41738` and open the same URL, then `adb reverse --remove tcp:41738` when finished. The service binds only to IPv4 loopback. For real deployments use a dedicated HTTPS origin. Open it in the system browser to support file selection, downloads and clipboard permissions. Never pass an app token in the URL.

| Variable | Default | Purpose |
| --- | --- | --- |
| COMMUNITY_PORT | 41738 | Loopback TCP port |
| COMMUNITY_DATA_DIR | ~/.codex-go-community | Local SQLite and WAL directory |
| COMMUNITY_FILES_DIR | unset | Existing external mount. A private codex-go-community-files subdirectory is used. Otherwise files live under DATA_DIR/files. |
| COMMUNITY_ORIGIN | unset | Exact HTTPS origin without a trailing slash. Enables host enforcement and secure cookies. |
| COMMUNITY_MAX_FILE_BYTES | 104857600 | Maximum size per file. Match proxy settings. |
| COMMUNITY_USER_BYTES | 1073741824 | Stored bytes per user including historical files and pending uploads. |

Accounts use independently salted scrypt verifiers and 30-day HttpOnly, SameSite=Strict session cookies. Each file uploads immediately upon explicit selection. Up to 12 files can belong to one release. The server stores original names in SQLite and random IDs on disk. Downloads use attachment disposition and include a SHA-256 digest in the project metadata. Unassociated files lose download access immediately. An hourly job deletes database-tracked unassociated files older than 24 hours. Newly abandoned uploads may count against quota for up to 25 hours. Inspect interrupted .part files manually while stopped. Never expose the volume via a static file server.

## Installation for community.solnext.app

This is an operator-run Linux template. No public service is started by the local preview. Use one Node process, a local disk for the database and a separate persistent block volume or mounted file share for attachments. Do not place SQLite WAL files on network storage. The volume must support private permissions, exclusive file creation and atomic rename. Mount it persistently at /srv/community-volume. The service checks the mount point before starting. Reserve disk space, set capacity alerts, and confirm write access under the service account.

Prepare DNS and a valid TLS certificate for the selected hostname through your existing ingress process. The example assumes Nginx loads /etc/nginx/conf.d/*.conf inside its http context and the certificate is provisioned by your operator. Confirm no other virtual host owns the name. The rate limits assume direct client connections to Nginx. If using a CDN, configure trusted real IP handling at your edge first. Check that /usr/bin/node is Node 24.14 or newer.

After review and authorization, from this directory on the target host run the following as the administrator.

```sh
set -eu
/usr/bin/node --version
/usr/bin/node --test test/*.test.mjs
mountpoint -q /srv/community-volume
id cgcommunity >/dev/null 2>&1 || useradd --system --user-group --home-dir /var/lib/cg-community --shell /usr/sbin/nologin cgcommunity
install -d -m 0755 /opt/cg-community /opt/cg-community/public
install -m 0644 server.mjs store.mjs moderate.mjs package.json /opt/cg-community/
install -m 0644 public/* /opt/cg-community/public/
install -d -o cgcommunity -g cgcommunity -m 0700 /var/lib/cg-community /srv/community-volume/codex-go-community-files
install -m 0644 deploy/community.service /etc/systemd/system/cg-community.service
systemctl daemon-reload
systemctl enable --now cg-community
systemctl is-active cg-community
curl --fail --silent --show-error -H 'Host: community.solnext.app' http://127.0.0.1:41738/api/me
install -m 0644 deploy/community.nginx.conf /etc/nginx/conf.d/cg-community.conf
nginx -t
systemctl reload nginx
curl --fail --silent --show-error https://community.solnext.app/api/me
```

Before admitting public uploads, establish acceptable-use terms, privacy and retention rules, an abuse contact, content review and storage monitoring. Files are not automatically scanned or executed. The first version has no email recovery, verified identity, app SSO or multi-node synchronization. Restrict registration at ingress if open signups exceed your moderation capacity. Do not expose port 41738. Keep secrets, backups, private mounts and machine addresses outside this repository.

## Operator tools

Moderation runs locally only. Substitute the IDs printed by the first command. Hiding a project also blocks attachment downloads. Resolving a report only records the decision time. Removing a comment is permanent.

```sh
community_admin() {
  sudo -u cgcommunity env COMMUNITY_DATA_DIR=/var/lib/cg-community COMMUNITY_FILES_DIR=/srv/community-volume /usr/bin/node /opt/cg-community/moderate.mjs "$@"
}
community_admin list
community_admin hide PROJECT_ID
community_admin restore PROJECT_ID
community_admin remove-comment COMMENT_ID
community_admin resolve REPORT_ID
```

For a consistent backup, stop this service, confirm the volume is mounted, and snapshot both storage paths at the same time. Keep encrypted, access-controlled backups. Restore both in a maintenance window and verify attachments on an isolated copy before resuming. Keep the previous /opt/cg-community release for rollback. Example backup to an operator-provided encrypted disk mounted at /mnt/backup follows.

```sh
set -eu
mountpoint -q /mnt/backup
mountpoint -q /srv/community-volume
umask 077
systemctl stop cg-community
trap 'systemctl start cg-community' EXIT
tar -cpf "/mnt/backup/cg-community-$(date -u +%Y%m%dT%H%M%SZ).tar" -C / var/lib/cg-community srv/community-volume/codex-go-community-files
systemctl start cg-community
trap - EXIT
```

## HTTP contract

GET /api/me returns the signed-in user or null and the current limits. POST /api/register and /api/login take name and password. Use the same-origin session cookie, Origin and X-Community-User (the current user ID) for authenticated POST requests. JSON is used except for raw file transfers. POST /api/logout ends the current session.

GET /api/projects accepts tab (discover, latest, mine, saved, drafts), q, author, kind and offset. A page contains at most 20 items. GET /api/projects/ID accepts release=VERSION_ID or draft=1. POST /api/files?name=ENCODED_NAME accepts application/octet-stream with Content-Length. GET /api/files/ID downloads an authorized file.

POST /api/projects takes title, summary, kind, tags, body, license, version, notes, files (IDs) and publish. Send id, current and draft from the loaded record to edit it. Stale edits return 409. Published releases are immutable. Project actions use POST /api/projects/ID/ followed by like or save (active), comments (body), remove-comment (comment), report (reason and optionally comment), or delete (draft and expected release ID). GET /api/projects/ID/comments?offset=0 reads 50 comments at a time.
