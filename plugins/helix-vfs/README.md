# Helix cloud storage connections for PDI (`vfsc://`)

This plugin lets PDI read and write Amazon S3 (and S3-compatible stores such as MinIO), Azure Blob Storage / Data
Lake Gen2, Google Cloud Storage, and Windows or Samba shares (SMB) through **named connections**. A transformation or
job refers to a file as:

```
vfsc://<connection>/<path inside the connection>
```

For example, `vfsc://sales/2026/q1/orders.csv`. The `.ktr` or `.kjb` file holds only the connection's name, never a
key or a password. Every PDI step that reads or writes files through PDI's VFS can use these addresses: Text file
input and output, CSV, JSON, Excel and the rest.

The plugin is built on the shared storage library [rmansoor/vfs](https://github.com/rmansoor/vfs), which the Helix
server uses for its own VFS connections. It adds a new scheme, `vfsc`, and leaves PDI's own VFS connections
(`pvfs://`) as they are. The two can be used side by side.

Jira: CWBA-395.

## Version, name and licence

The plugin has its own semantic version, in `VERSION` (now `0.1.0-SNAPSHOT`), which has nothing to do with the version
of PDI it is built for. The jar is `helix-vfs-core-<version>.jar` and the zip `helix-vfs-plugin-<version>.zip`
(Maven group `com.crosswalkdata.helix`); the Java package is `com.crosswalkdata.helix.vfs`; the jar's manifest names
CrossWalk Data as its vendor. What stays as it was, so that saved connections and runs keep working: the `vfsc` scheme,
the metastore element type name "Cloud storage (VFS) connection" (what PDI stores a connection under; a Java class
name is never stored), and the plugin and extension point ids. See [RELEASING.md](RELEASING.md) for versions and
releases. The plugin is CrossWalk Data's proprietary software with its source visible: see [LICENSE.txt](LICENSE.txt)
and [NOTICE.txt](NOTICE.txt).

## Installing

Unzip `helix-vfs-plugin-<version>.zip`:

| Where PDI runs | Folder |
|---|---|
| Spoon, Pan, Kitchen, Carte | `data-integration/plugins/` |
| Helix server | `pentaho-solutions/system/kettle/plugins/` |

The zip has one folder, `helix-vfs/`. Restart PDI or the server afterwards. On start-up the log says
`Cloud storage (VFS): vfsc:// mounted ([s3, azure, gcs, smb])`. SMB is listed only when PDI's `lib/` has Bouncy Castle
1.79 or later (`bcprov-jdk15to18` or `bcprov-jdk18on`; PDI 11.1 has `bcprov-jdk15to18` 1.85.2); otherwise the log says
`Cloud storage (VFS) doesn't offer SMB ...` and why.

## Making a connection in Spoon

Make a new VFS connection (in the View tab, under **VFS Connections**), choose **Cloud storage (VFS)** as the
connection type, and fill in:

- **Storage**: Amazon S3 and S3-compatible, Azure Blob Storage / Data Lake Gen2, Google Cloud Storage, or SMB
  (Windows and Samba shares).
- **Bucket, container or share**. For SMB, the share: `\\server\share` or `//server/share`.
- **Folder inside it** (optional): the connection can't reach anything outside this folder.
- **Authentication**: the sign-in method. The fields below it change with the method you pick. Fields marked `*`
  are required. Secret fields show dots.

| Amazon S3 | Azure Blob Storage | Google Cloud Storage |
|---|---|---|
| ![S3](docs/vfsc-dialog-s3.png) | ![Azure](docs/vfsc-dialog-azure.png) | ![GCS](docs/vfsc-dialog-gcs.png) |

**Test** connects to the bucket or container and checks that it can be read. Errors name the problem but never
show a secret.

A PDI that is already running (Carte, a Tray worker) finds a connection saved after it started without a restart.
A name it can't find is looked for again after 10 seconds. A change to a connection it has already used needs a
restart, as for PDI's other VFS connections.

| Storage | Sign-in methods | Notes |
|---|---|---|
| Amazon S3 | Access key and secret key (optional session token); default credentials (IAM role or environment) | For MinIO and other S3-compatible stores, set **Endpoint** and choose **Path-style addresses: true**. |
| Azure | Account key; SAS token; service principal (Microsoft Entra ID) | **Endpoint** is only needed for Azurite or a sovereign cloud. |
| Google Cloud Storage | Service account key (the JSON file's content) | **Endpoint** is only needed for an emulator. |
| SMB (Windows and Samba shares) | User name and password (NTLM), with an optional **Domain** | SMB 2 and 3 only, always signed; **Port** is 445 when empty; **Encryption: required** refuses a server that doesn't encrypt. **User name** is the account alone (no `DOMAIN\` or `@domain`). |

**Samba shares need two settings.** Samba follows a symbolic link on the server itself and shows every client the file
it leads to, so no client can tell a link from a file: without these settings a link in the share can lead outside the
connection's folder. Set, on every Samba share a connection uses:

```
follow symlinks = no
wide links = no
```

Windows shares need no setting: the plugin checks Windows symbolic links itself. The dialog shows this note for SMB.

### Secret fields

On a desktop, connections are saved in PDI's metastore (`~/.pentaho/metastore` unless `PENTAHO_METASTORE_FOLDER`
says otherwise), like every other PDI connection, each secret in a field of its own. A secret field takes:

- **A variable**, such as `${AWS_SECRET_KEY}`. It is saved as written, and resolved when the connection is used, in
  the variables of the transformation or job that uses it: a parameter, a variable that the **Load Secrets** job entry
  sets, `kettle.properties`, or the environment. A run where the variable isn't set fails with
  "the variable in '<field>' is not set here".
- **The secret itself**, only when PDI's **AES password encoder** is on. Without it the dialog doesn't save the
  connection and says what to do instead.

To turn on the AES encoder, for Spoon, Pan, Kitchen and Carte alike:
1. In `data-integration/classes/kettle-password-encoder-plugins.xml`, list the AES encoder (it is there, commented out).
2. In `kettle.properties`: `KETTLE_PASSWORD_ENCODER_PLUGIN=AES`, and `KETTLE_AES_KEY_FILE=<a file only PDI's users can
   read, holding a key of 16, 24 or 32 bytes>`. Every PDI that uses the connections needs the same key.

A connection saved by an earlier version of this plugin still works. Its dialog says so; save it again to store its
secrets as described here.

PDI keeps one file system per connection: its secrets are resolved when the first run opens it, and kept until PDI
closes it (when PDI stops).

Secrets never go into a `.ktr` or `.kjb`, and they never appear in PDI's log or in error messages.

## Using a connection in a step

Type or paste a `vfsc://` address into the step's file name. For example, Text file output with the file name
`vfsc://sales/exports/2026/orders` and the extension `csv` writes `exports/2026/orders.csv` in the connection.

- Paths are relative to the connection's root, which is the bucket or container plus the optional folder. A path
  can't go above it: `..`, `%2e%2e`, backslashes and similar are refused.
- **New folders.** In S3, in Azure without a hierarchical namespace, and in GCS, a folder exists only while
  something is in it. PDI makes the output's folder first and then writes into it, which works: the plugin
  remembers folders it has made until something is written into them. Such a folder exists only for that PDI
  process. A folder that should stay empty can't be kept in these stores.
- Appending to an existing file isn't supported (object stores replace whole files). Turn off **Append** in Text
  file output.

## On a Helix server

When PDI runs **inside** a Helix server (a scheduled or background run of a `.ktr` or `.kjb`), `vfsc://` does not
use PDI's metastore. It uses the **server's VFS connections** (Administration › VFS connections), with the server's
permissions:

- A connection is used **as the user the run is for**: the signed-in user who started it, or the schedule's owner
  when a schedule runs it. The server takes the user only from its own session, never from the transformation, a
  parameter or a variable.
- A connection that isn't shared with that user doesn't exist for them. The step fails with "There is no cloud
  storage connection with this name that you may use."
- Reading needs **Read**. Writing, making folders and deleting need **Write**. Administrators can read every
  connection but write only where a connection is shared with them.
- Every call is checked against the user's shares when it is made, and logged on the server's audit logger
  `org.pentaho.platform.vfs.audit`. Removing a share stops the next call, including in a run that is still going.
- A run that somehow has no user is refused with: "Cloud storage connections on this server need a signed-in user,
  or a schedule's owner; this run has none."
- No secret reaches PDI: the server keeps them and does the storage calls itself.

So the same transformation can be built in Spoon against a desktop connection called `sales`, and then run on the
server against the server's connection with the same name.

**Runs on remote workers.** A transformation sent to a stand-alone Carte or a Tray worker runs **outside** the
server. There `vfsc://` uses that worker's own PDI metastore, as on a desktop, not the server's connections. Give the
worker its own connection with the same name, or keep such files on the server.

## Messages

| Message | What it means |
|---|---|
| There is no cloud storage connection with this name. | Desktop: no `Cloud storage (VFS)` connection by that name in the metastore. |
| There is no cloud storage connection with this name that you may use. | Server: the connection doesn't exist or isn't shared with the run's user. |
| You may not … in this connection. | Server: the user's share doesn't allow this, typically a write with Read only. |
| PDI couldn't read its saved connections (…). Check that PDI's metastore locator plugin is installed. | PDI is missing its `pentaho-metastore-locator-plugin`, which every PDI distribution ships. |

## Building and testing

```
mvn -f plugins/helix-vfs/pom.xml verify -Dhelixvfs.emulators.required=true
```

- Builds the plugin and its zip (`assemblies/target/helix-vfs-plugin-*.zip`).
- For a PDI without Bouncy Castle in `lib/` (the CrossWalk pdi-ce 3.0.0 line on PDI 10.1 has none), add
  `-Dhelixvfs.bundle-bouncycastle=true`: the zip then carries `bcprov-jdk18on` in `lib/`, which SMB needs. PDI 11.1
  has its own (`bcprov-jdk15to18` 1.85.x), so the default zip leaves it out.
- The end-to-end tests run real transformations in Docker against MinIO, Azurite, fake-gcs-server and Samba
  (`SmbTransformationTest`).
  - Without Docker they are skipped.
  - With `-Dhelixvfs.emulators.required=true` they fail instead of being skipped. CI
    (`.github/workflows/helix-vfs.yml`) uses that setting.
- The library comes from the `rmansoor/vfs` GitHub Packages registry.
- The server-side behaviour is tested against an in-memory stand-in for the server's service
  (`ServerTransformationTest`).
