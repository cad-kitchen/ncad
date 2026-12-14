# nCAD

nCAD is a programmable CAD system built with Clojure and Open CASCADE. Edit project data, inspect 3D models, and generate drawings and specifications in the browser. The server stores the edit history in PostgreSQL and loads model-building code from Git.

## Quick start

Run the commands below from the repository root. You need Make, JDK 21 or later, the Clojure CLI, Node.js 20 or 22+ with npm, Docker with Compose, and Git. Building OCCT also requires Bash, curl, CMake, Ninja, and a C++17 compiler.

```sh
make install
make dev
```

The first command downloads and builds OCCT 8.0.1 in `.cache`. If OCCT is already installed, set `OCC_PREFIX` and skip that step. The second command bundles the browser libraries, builds JNI, starts PostgreSQL, and starts the HTTP and nREPL servers. Open the [dashboard](http://127.0.0.1:8097/). Use `make dev PORT=8098` to choose another port. If you set `NCAD_WAL_JDBC_URL`, the server uses that database and Compose is skipped.

| Command | Purpose |
| --- | --- |
| `make web` | Install the locked npm dependencies and bundle browser libraries |
| `make kernel` | Build the Java code and native JNI library |
| `make build` | Build both the browser libraries and the kernel |
| `make test` | Build the kernel, check the Polylith workspace, and run Clojure and JavaScript tests. Requires Docker and Node.js 20 or 22+. |
| `make lint` | Populate the clj-kondo cache and lint the Clojure code |
| `make verify` | Run the [full verification suite with coverage](#verification) |
| `make package` | Build the kernel and [uberjar](#build-and-run-the-uberjar) for the current platform |

## Architecture

The Polylith workspace is at the repository root. The `libs/cad-kernel` library builds and measures geometry using JavaCPP and Open CASCADE. The `components/cad-kernel` component exposes kernel operations and geometry tree construction to Clojure. `cad-model` processes commands in order within each project, records them in PostgreSQL, and notifies subscribers of new revisions. `cad-geometry` sends document changes to the application's `update-scene` function and applies the result to the 3D scene. The `projects/ncad` project assembles these components and the `cad-api` HTTP base.

**Component APIs** · [cad-model](components/cad-model/README.md) · [cad-kernel](components/cad-kernel/README.md) · [cad-geometry](components/cad-geometry/README.md) · [cad-drawing](components/cad-drawing/README.md) · [cad-specification](components/cad-specification/README.md) · [runtime](components/runtime/README.md)

## Run nCAD

Run the following Clojure CLI commands from the repository root. This setup was tested on macOS arm64 with JDK 25, Clojure 1.12.4, JavaCPP 1.5.14, and OCCT 8.0.1. You need the Clojure CLI, JDK 21 or later, and a C++17 compiler. Measuring native coverage requires matching versions of Clang, llvm-cov, and llvm-profdata. On macOS, use the tools from Xcode.

The build looks for OCCT in `.cache/occt-8.0.1/install`. To use a separate installation, set `OCC_PREFIX` to a directory with `include/opencascade` and `lib`, including TKHLR and TKMesh. `make install` runs the [OCCT installer](scripts/install-occ.sh).

```sh
clojure -M:build
clojure -M:dev:test
clojure -M:dev
```

The first two commands build the JNI library and run the tests. The last opens a REPL. If your Clojure CLI installation has rlwrap, you can run these commands with `clj`.

## Project dashboard

Existing installations use the Compose project name `ncad-polylith` and the volume `ncad-polylith_postgres-data`. When moving the workspace, keep `.ncad/` at the repository root or set `NCAD_GIT_DIR` and `NCAD_MESH_DIR` to the previous paths. Use the same database settings and `NCAD_WAL_WORKSPACE` to reconnect to existing data.

To start the service manually, run these commands.

```sh
docker compose up -d --build --wait postgres
make build
clojure -M:dev:repl 8097
```

The [home page](http://127.0.0.1:8097/) opens the dashboard. It shows project, attachment, and Git repository counts, PostgreSQL availability, JVM uptime, system memory, and JVM heap usage. An open dashboard refreshes its metrics every 15 seconds. Automation can use `GET /api/status`.

The [API reference](http://127.0.0.1:8097/api) lets you search public HTTP operations by method, path, and description. Expand an operation to see parameters and request and response schemas. Agents can use `GET /api/openapi.json` and `GET /api/help`. The [help page](http://127.0.0.1:8097/help) uses the same guide and includes a document-editing example.

A new project in **Projects** starts with an empty EDN map `{}`. The Data and Journal tabs are available immediately. The 3D, drawing, specification, and statistics tools depend on which methods the attached code provides.

### Attach a program

1. Under **Repositories → Add repository**, enter a name, URL, and branch. If the program lives in a subdirectory, specify the directory containing its `deps.edn`. The server needs Git.
2. Under **Project settings → Repository**, select the repository and click **Attach**. Each project can have one attachment at a time. Multiple projects can use the same repository.
3. Edit the code in Git. **Sync from Git** fetches the latest commit on the branch and updates the catalog. **Reattach** loads the commit into a fresh SCI environment and builds a scene if the program provides a geometry handler. On failure, the previous attachment remains active. On success, the server switches the project, removes the previous subscription, and releases the previous bodies after active readers finish. The project keeps its data and WAL.

PostgreSQL stores the Git URL and settings in `ncad_git_repositories`. The `ncad_project_git` table stores one row per project with the full commit SHA and build ID. The bare Git cache lives in `.ncad/git` or `NCAD_GIT_DIR`. With a populated cache the service can restart offline. Rebuilding an empty cache requires the remote to serve the pinned commit. Back up the cache with the database if you use force pushes.

The server reads public Git repositories over HTTPS from GitHub, GitLab, and Bitbucket. For a self-hosted Git server, add its hostname to the comma-separated `NCAD_GIT_ALLOWED_HOSTS` list. For SSH, use the `git` user and configure `NCAD_GIT_SSH_KEY_PATH` with a read-only key and `NCAD_GIT_KNOWN_HOSTS_PATH` on the server. nCAD only reads from Git and accepts repository URLs without embedded credentials.

To connect a private GitHub repository over HTTPS, create a [fine-grained personal access token](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens#creating-a-fine-grained-personal-access-token) for the repository with **Contents: Read-only** permission. In **Add repository**, enter its HTTPS URL and paste the token into **GitHub HTTPS token**. Use an HTTPS connection to nCAD or an SSH tunnel to enter credentials. nCAD stores the token for that repository in PostgreSQL and uses it to fetch revisions. API responses omit the token. To rotate it, open the repository and choose **Change HTTPS token**. The replacement is saved after a successful sync. The source preview follows the instance's existing read access rules.

For local development, you can allow one specific directory. This example uses a separate `ncad-monolith` repository alongside `ncad`.

```sh
export NCAD_GIT_LOCAL_REPOSITORY="$(cd ../ncad-monolith && pwd -P)"
clojure -M:dev:repl 8097
```

In the attachment form, use a `file://` URL with the full path to the permitted directory and select the `main` branch. Local URLs are disabled by default. Git reads committed files only.

### View controls

In **3D → Saved views**, enter a name and click **Save new**. PostgreSQL stores the camera, active grouping field, selected values, group colors and opacity, and per-object opacity by ID. **Restore** opens the saved view at the current revision. **Update** saves the current settings to the selected view. Saved views are shared across the project.

Use **Project settings** to attach a repository and save shared settings in PostgreSQL. The 3D settings cover model color, background, and opacity. Drawing settings cover the standard, scale, view boundary, fonts, and dimension marks. Group and object settings override the project's 3D settings. Explicit settings on a saved drawing override project settings. **Use project defaults** restores the project's appearance settings for that view.

In **Views and sections**, use **⋯ → + View** to drag a window over the model. For **+ Section**, pick two points on the section line in plan. Drag the boundary to move it or use the square handles to resize it or move the endpoints. The dashed line shows depth. The arrow shows the viewing direction. PostgreSQL stores the name, labels, depth, GOST or ASME standard, and filters for each view. Editing a view leaves the model command history untouched.

The cube in the 3D view shows the current orientation. Click a face for an orthographic view or a corner for an isometric view. Use **Undo** and **Redo** next to it for named views and sections. A drag counts as one step, and undoing or redoing it saves the result to the project. Use Ctrl/⌘+Z, Ctrl/⌘+Shift+Z, or Ctrl+Y. The browser keeps the last 50 edits until the page reloads.

The **Camera** menu next to the cube sets the projection and orbit center. Both settings are saved and restored with the camera in **Saved views**.

Under a view's **Filters**, add a field and select values. Values within a field are combined with OR. Conditions across fields are combined with AND. **Use 3D filter** copies the current 3D selection once. Filters use the timeline revision. In the `drawing.clj` context for a named view, `:members` contains body and instance IDs that passed the filters and view bounds check. `:entities` contains their placements. Within a shared body, `:instance-indices` maps them back to indices in the original scene.

### Web interface

In `bases/cad-api`, http-kit handles HTTP requests. Reitit assembles the routes in `src/ncad/cad_api/http.clj`. The server renders the project list, project form, repository pages, and workspace. The entry point for page markup is `ui/pages.clj`. View functions return Hiccup, which Chassis renders as HTML for HTTP responses and SSE events.

Shared navigation lives in `ui/layout.clj`, reusable elements in `ui/components.clj`, and workspace panels in `ui/project/`. To apply Clojure edits in a running REPL, call `(ncad.repl/reload!)` and refresh the page.

The browser subscribes to `GET /ui/projects/{id}/stream`. Datastar uses `patch-elements` to update the attached repository name and error message. `patch-signals` carries the build status, revision, settings, and journal position. The client fetches new journal rows using that position and keeps open rows intact. Expanding a row loads the source function and event. Opening a settings dialog fetches its forms. The server renders the specification table for the selected revision, and the browser maintains the instance selection.

Three.js renders 3D models with WebGL 2. Instances share prototype geometry. nCAD handles saved views, navigation, focus regions and picking in model coordinates. The 2D drawing viewer has its own rendering path. CodeMirror and Chart.js load on the screens that use them. Their DOM nodes persist through model updates. The editor keeps a draft of unsaved changes.

Run `make web` after changing the npm dependencies or bundle entry points. It uses `npm ci` when the lockfile or package manifest changes. esbuild writes Three.js, CodeMirror and Chart.js to the ignored `bases/cad-api/resources/ncad/cad_api/web/vendor/` directory. The server serves these modules and the pinned Datastar script locally. Edits to nCAD's own browser modules only require a page refresh during development. For JavaScript tests alone, run `npm ci` once and then `npm test`.

### HTTP API

`bases/cad-api` calls `transact!` on the request thread. Subscribers update the geometry and meshes in the background. Drawing and specification requests identify a build and revision. Meshes go in `.ncad/meshes` or the directory set by `NCAD_MESH_DIR`.

| Route | Purpose |
|---|---|
| `GET /api/projects` | List projects |
| `POST /api/projects` | Create a project with `name` and optional `description` |
| `GET /api/projects/{id}` | Get project state and revision |
| `GET /api/projects/{id}/tree` | Get the EDN tree and revision |
| `POST /api/projects/{id}/tree` | Apply a synchronous edit from `source` based on `revision` |
| `POST /api/projects/{id}/groups` | `{"revision":3}` returns available methods. Include `"selector":{"source":"method","key":"Diameter"}` to get groups. |
| `GET, POST /api/repositories` | Read the catalog or register a repository with `{"name":"App","gitSource":{"remote":"https://github.com/team/app.git","branch":"main","directory":""}}` |
| `GET /api/repositories/{id}` | Get the latest synced commit and source files keyed by Git path |
| `POST /api/repositories/{id}/sync` | Sync the branch with an empty object `{}` |
| `POST /api/projects/{id}/repository` | Attach a `repositoryId` with an optional full `commit` to check that the catalog SHA has not changed |
| `GET, POST /api/projects/{id}/settings` | Read or write the project's 3D and drawing settings. Writes take `settings` and `expectedVersion`. |
| `GET /api/projects/{id}/builds/{buildId}/scene` | Get the 3D mesh manifest |
| `GET /api/projects/{id}/builds/{buildId}/history/{revision}` | Get the 3D mesh manifest for a saved revision |
| `GET, POST /api/projects/{id}/views` | List or save named views. A write takes `id` (UUID), `expectedVersion` (0 on creation), and `view`. Set `view: null` to delete a view. |
| `POST /api/projects/{id}/drawing` | Get a view or section by `buildId`, `revision`, and `request` |
| `GET /api/projects/{id}/specifications` | List specification names and the attached `buildId` |
| `POST /api/projects/{id}/specifications` | Calculate a specification by `buildId`, `revision`, and string `name`. Returns `{buildId, revision, name, table}`. |
| `POST /api/projects/{id}/statistics` | Get charts by `buildId`, `revision`, and dashboard `name`. Include `historical: true` for timeline requests. |
| `GET /api/projects/{id}/commands?before=42` | Get commands before a journal position. Omit the parameter to get the latest page. |
| `GET /api/projects/{id}/commands?id=<uuid>` | Get a command's source function and result. SSE publishes summary rows. |
| `POST /api/projects/{id}/commands` | Run one Clojure function against the current project document |
| `GET /api/projects/{id}/stream` | Stream SSE with `project` and `history` signal fields. Clients using the old format should read these fields directly in place of `JSON.parse(signals.snapshot)`. |
| `GET /api/projects/{id}/timeline` | List model revisions with commands and timestamps |

Read command source from `command.formSource` in journal pages and command details. Structured edits use EDN text there to preserve values and metadata. Clients that previously read structured edits from `command.form` should parse `command.formSource` as EDN.

### Project charts

```clojure
(ns example.stats (:require [ncad.statistics :as stats]))

(defmethod stats/make-dashboard "Overview" [_ {:keys [document]}]
  [{:id "fields" :title "Project fields" :type :bar
    :labels ["Keys"] :series [{:label "Count" :values [(count document)]}]}])
```

Chart types include `:bar`, `:grouped-bar`, `:line`, `:pie`, and `:doughnut`. Each series contains one number per label. Use a single series of nonnegative numbers for pie and doughnut charts.

### Edit project data with a function

Set `NCAD_URL` to the server URL and `PROJECT_ID` to the project UUID.

```sh
curl -sS -X POST "$NCAD_URL/api/projects/$PROJECT_ID/commands" \
  -H 'Content-Type: application/json' \
  -d '{"source":"(fn [doc] (assoc doc :height 20))","transactionId":"height-001"}'
```

The function receives the project map as it exists when the server acquires the project lock. The server validates the result and returns a receipt such as `{"revision":1,"duplicate":false}`. If the data and metadata match, the revision stays the same. The command journal records the function's source.

Both control fields are optional. `expectedRevision` specifies which revision the command can edit. A stale revision yields HTTP 409. `transactionId` supplies a retry key scoped to the project. Retry the original request with the same key to receive the original revision and `duplicate: true`, even after a server restart. Use a fresh key for the next independent edit.

Send one explicit `(fn [doc] expression)` form of up to 8 KiB. It can use `->`, `if`, `let` with simple names and one body expression, collection reads and updates, arithmetic, `meta`, `with-meta`, `vary-meta`, and `mapv` and `filterv` over vectors. Numeric literals follow EDN. The example below changes a type's diameter by its stable ID, regardless of its position in the catalog.

```clojure
(fn [doc]
  (assoc doc :types
         (mapv (fn [t]
                 (if (= "rod-12" (:id t))
                   (assoc t :diameter 16)
                   t))
               (:types doc))))
```

In **Data**, attach metadata directly to a node, as in `^{:drawing/group :bottom} [:slab {:id "floor" :type-id :plate}]`. Read it in Clojure with `(meta (get-in document [:tree 0]))`. A metadata-only edit creates a revision and is recorded in the WAL. When sending a map through the API, use `(ncad.project.document/edn-source document)` as `source` to include metadata in the EDN.

**Model history** shows saved revisions in 3D, drawings, and specifications. The code at the currently attached commit builds historical geometry. For a historical drawing, send the revision and `historical: true`. For a specification, set the revision in the regular request. **Back to live** returns to the current scene.

`cad-model` holds the current document and revision. HTTP reads the model snapshot directly. The timeline lists revisions through the current one and includes journal positions and timestamps for commands submitted through the API. A command that leaves the document intact still has a journal position. The server keeps source forms, results, and the processed transaction ID index in memory. To retrieve a historical revision, the model reads the PostgreSQL WAL and runs the saved forms in the same restricted interpreter used for writes. The cache holds up to four requested documents per workspace. When moving forward in history, the server can start from the nearest cached document. It computes the historical entity map when requested for statistics.

The server binds to loopback by default and restores projects from the PostgreSQL WAL at startup. By default nCAD connects to the Compose database `ncad` at `127.0.0.1:5544` with username and password `ncad`. `NCAD_POSTGRES_PORT` changes the port in both Compose and nCAD. For another connection, set `NCAD_WAL_JDBC_URL`, `NCAD_WAL_USER`, and `NCAD_WAL_PASSWORD`.

The WAL lives in `ncad_project_wal` in the active PostgreSQL schema. `NCAD_WAL_WORKSPACE` selects a workspace and defaults to `default`. The connection must keep a single PostgreSQL session, which holds the workspace lock while nCAD runs. To set nCAD's HTTP port on the command line, run `clojure -M:dev:serve 8093`.

### PostgreSQL migrations

At startup, Migratus applies migrations before reading data. For a first installation, use an empty database or a separate empty PostgreSQL schema. Select a schema using `?currentSchema=office` in the JDBC URL. The default is `public`. Subsequent runs skip applied migrations.

Run the following commands from the repository root to check migration status or apply migrations independently of the server. Both commands use the same PostgreSQL connection settings as the server.

```sh
clojure -M:migrate status
clojure -M:migrate up
```

The initial migration creates six tables for the WAL, project settings, views, focus regions, Git repositories, and project attachments. Migratus records migration versions in `ncad_schema_history`. The migration expects a fresh schema. Back up existing installation data before applying it. [Initial schema](libs/postgres/resources/ncad/migrations/001-initial-schema.up.sql)

For each schema change, add a pair of SQL files such as `002-add-view-index.up.sql` and `002-add-view-index.down.sql`. Separate SQL statements with `--;;` on its own line. Each migration and its ID are committed in one transaction. If a migration fails, resolve the error and run `up` again.

### Build and run the uberjar

Build JNI and the uberjar on the target OS and architecture. Headless OpenJDK on Ubuntu needs `libharfbuzz0b`, `libfontconfig1`, and `fonts-dejavu-core` to measure text. The JAR includes the browser libraries and Geist Mono for drawings. Node.js and npm are only needed at build time. On Linux, if the OCCT shared libraries live outside the installation used to build JNI, set `LD_LIBRARY_PATH` to their directory.

```sh
make package
java --enable-native-access=ALL-UNNAMED -jar target/ncad.jar 8097
```

To serve nCAD on a local network, set `NCAD_HTTP_BIND` to the server's IPv4 address on that network. In the firewall, allow inbound access to the port only from the local subnet. Use that address and port for the site and API.

On a local network address, writes require `NCAD_WRITE_TOKEN`. The service is read-only until a token is configured. The browser prompts for it on the first write. API clients must send `Authorization: Bearer <token>`. Read operations, including POST requests for groups, drawings, specifications, and statistics, stay available. Set the token to require it on loopback as well. Plain HTTP transmits the token over the network without encryption.

Repository code runs in the HTTP server's JVM. Loading code and calling a handler each have a 30-second deadline. SCI checks it at interpreted function entry, during loops, and during supported sequence operations. Exceeding it raises `handler-timeout`. Set the JVM property `ncad.repository.timeoutMs` to change the deadline. A long native OCCT call can return after the deadline. Repository code shares memory with the server, so attach trusted code.

After each command, the document may use up to 8 MiB as UTF-8 EDN including metadata. The JVM property `ncad.document.maxBytes` sets the limit. The server checks the result before appending to the WAL. Older revisions still recover if you lower the limit. `GET /tree` returns 413 for a document above the limit. Submit a command to shrink it. Pass JVM properties through the Clojure CLI as `-J-Dname=value`.

After a successful **Reattach**, nCAD switches the project to the new build. The last reader of the previous build releases its OCC bodies and mesh directory. On regular shutdown, the active build's cache stays on disk for recovery. `GET /views` reports damaged records in `invalidViews` with their IDs and versions so clients can repair or delete them.

After losing the PostgreSQL connection, the server reacquires the workspace lock and checks the latest WAL ID. If it loses the COMMIT response, it checks the inserted row's ID. If another writer updates the WAL while the connection is down, the workspace state must be recovered. If the client loses a response, retry with the same `transactionId`.

### REPL development

`clojure -M:dev:repl 8097` starts the dashboard on port 8097 and nREPL with CIDER middleware in the same JVM. It writes the nREPL port to `.nrepl-port` in the current directory. In Calva, choose **Connect to a Running REPL Server** and use that port on `127.0.0.1`.

```clojure
(require '[ncad.repl :as repl])
(repl/reload!)
```

Reloading reads the HTTP, project, and repository attachment code again. The server keeps the same port, models, and journals. Refresh the browser to see HTML, CSS, and JavaScript changes. To load committed application code, reattach its repository. Changes to component JVM types or the native library require a new process.

Open a project using its ID from the project list.

```clojure
(require '[ncad.repl :as repl])
(repl/list-projects)
(def p (repl/project "PROJECT_ID"))
(repl/snapshot p)
(swap! p assoc :height 25)
```

## Java kernel API

| Package | Contents |
|---|---|
| `ncad.kernel` | OCC shapes and operations. `CadKernel` builds shapes, `Measurements` measures them, `Transforms` copies and transforms them, `Tessellation` builds meshes, and `Drawings` computes sections and projections. |
| `ncad.kernel.geometry` | Coordinates, radii, planes, rigid transforms, and segments for profiles and sweep paths |

`Coordinates` defines points and vectors, `Shape` defines shapes, and `Segment` defines segments. Operation options and results live with their corresponding operations. `Measurements.Bounds3` describes bounds, `Tessellation.MeshOptions` and `Tessellation.Mesh` describe tessellation settings and results, and `Drawings.Projection` and `Drawings.Drawing` describe projections and sections.

Geometry operations leave their input objects open. The caller owns the returned shapes and closes them with `try-with-resources` or `with-open`.

```java
import ncad.kernel.CadKernel;
import ncad.kernel.Measurements;
import ncad.kernel.geometry.Coordinates.Point3;
import ncad.kernel.geometry.Coordinates.Vector3;
import ncad.kernel.geometry.Radius;

try (var disk = CadKernel.disk(new Point3(5, 5, 0), new Vector3(0, 0, 1), new Radius(2));
     var cylinder = CadKernel.extrude(disk, new Vector3(0, 0, 4))) {
    System.out.println(Measurements.volume(cylinder));
}
```

`region` takes a `ClosedWire`. `extrude` takes a `Face` and returns a `Solid`. Boolean operations return a `Body`, which may contain several solids or be empty.

## Slab with a circular through-hole

```clojure
(require '[ncad.cad-kernel.interface :as cad]
         '[ncad.cad-kernel.tree :as tree])

(with-open [result (tree/make-entity
                    [:cut {}
                     [:extrude {:displacement [0 0 220]}
                      [:region {}
                       [:path {:start [0 0 0] :closed? true}
                        [:line {:to [6000 0 0]}]
                        [:line {:to [6000 4000 0]}]
                        [:line {:to [0 4000 0]}]]]]
                     [:cylinder {:center [1500 1000 0] :normal [0 0 1]
                                 :radius 200 :height 220}]])]
  (cad/section [{:source {:body-id "slab-1"} :shape result}]
               {:plane {:origin [0 0 110] :normal [0 0 1] :x-axis [1 0 0]}}))
```

The section contains four line segments and a circle with a radius of 200 mm. Each item in `:edges` contains a `:curve` and the original body's `:source` map. The result is plain Clojure data that remains usable after `with-open` exits.

`tree/make-entity` reads a vector of the form `[kind props & children]`. `:disk` creates a flat face. `:cylinder` extrudes a disk by `:height` along its normalized `:normal`. `:path` accepts `:line`, `:arc`, and `:bezier` children. `:region`, `:extrude`, `:sweep`, and `:transform` take one child shape each. `:cut` takes two and `:fuse` takes one or more. `:extrude` uses `:displacement`, `:sweep` uses `:radius`, and `:transform` uses `:matrix`. `tree/make-entity` closes intermediate native objects. The caller owns the returned object.

| Function | Input | Output |
|---|---|---|
| `path` | `:start`, a vector of `:segments`, and optional `:closed?`. Segments contain `:kind` and `:to`. An `:arc` needs a point `:via` on the arc. A `:bezier` needs 1 to 24 intermediate `:controls`. | Wire or ClosedWire |
| `region` | A closed planar wire or `{:kind :circle :center xyz :normal xyz :radius r}` | Face |
| `extrude` | A Face and a displacement vector in mm with a nonzero component along the normal | Solid |
| `cylinder` | A map with `:center`, `:normal`, `:radius`, and `:height` | Solid |
| `sweep` | `{:kind :circle :radius r}` and a Wire. The start and tangent of the wire determine the initial profile center and normal. | Solid |
| `cut`, `fuse` | A body and tool for subtraction, or a nonempty vector of bodies for union | Body |
| `transform` | A shape and a row-major 4×4 rigid transform with translation in the last column | New object of the same type |
| `section` | A vector `[{:source {:body-id id} :shape body} ...]` and a view with `:plane {:origin xyz :normal xyz :x-axis xyz}` | 2D section edges |
| `project` | The same bodies and view as `section`, plus `:depth {:front f :back b}`. The default is `:hidden-line? true`. | 2D projection edges |
| `tessellate` | A body and `{:deflection d :angular-deflection a}` with the linear tolerance in mm and angular tolerance in radians | `double[] :positions` and `int[] :indices` |

All dimensions are in millimeters, and IDs are unique within each request. The plane's `:normal` and `:x-axis` are perpendicular. Projection depth spans from `-back` to `+front` along the normal, with positive total thickness. Visibility is computed across the scene. `:hidden-line? false` also includes hidden edges.

Output curves include `:line` with `:a` and `:b`, `:arc` with `:a`, `:via`, and `:b`, `:circle` with `:center` and `:radius`, and `:bezier` with `:poles`. Rational Bézier segments also have `:weights`. For free-form curves, OCCT may split an edge into multiple segments. The caller owns each native result and closes it with `with-open` or `.close` after use.

## Data contracts

The `cad-kernel` adapter validates input EDN against Malli schemas. If the third segment is an arc missing its `:via` point, `cad/path` throws `IllegalArgumentException` with the path `[:segments 2 :via]`. The Java API checks geometry parameters, and OCCT determines whether an arc can pass through the three points.

The public interface exposes the path and drawing schemas. Integration tests check `section` and `project` results. You can also validate data in the REPL.

```clojure
(require '[malli.core :as m] '[ncad.cad-kernel.interface :as cad])

(def p {:start [0 0 0] :segments [{:kind :arc :to [10 0 0]}]})
(mapv :in (:errors (m/explain cad/path-schema p))) ; => [[:segments 0 :via]]
(m/validate cad/drawing-schema {:edges []})       ; => true
```

## Running user code

Component assembles the application and starts PostgreSQL storage, the model, scene management, and HTTP in dependency order. `cad-model` runs commands and replays the journal. `cad-api.http` defines routes, `cad-api.builds` loads and switches project builds, and `cad-api.repositories` manages the Git catalog and saved attachments. `runtime` creates a fresh environment for each attachment.

A Git repository needs two files to provide a program. Set its source directories and entry point in `deps.edn`.

```clojure
{:paths ["src"]
 :aliases {:ncad/app {:ns-default example.core}}}
```

Register the methods your program needs in `src/example/core.clj`. Load other program namespaces with `:require` as usual. A program can consist of a single specification.

```clojure
(ns example.core (:require [ncad.specification :as spec]))

(defmethod spec/make-specification "Summary" [_ {:keys [revision document]}]
  {:cells [["Revision" revision] ["Keys" (count document)]]})
```

The loader reads sources from Git under `:paths` and rejects external dependencies. Program code can use allowed Clojure functions and public nCAD namespaces.

| Method | Dispatch and inputs | Result |
|---|---|---|
| `ncad.geometry/update-scene` | Change `:kind` | Body and instance changes |
| `ncad.geometry/make-groups` | Name and snapshot | Vector of groups |
| `ncad.drawing/make-view` | Name and view context | Drawing tree |
| `ncad.specification/make-specification` | Name and snapshot | Table |
| `ncad.statistics/make-dashboard` | Name and snapshot | Vector of charts |

Method names are nonempty strings. A snapshot has the form `{:revision 3 :document {...}}`. Drawing and 3D groups share the same string instance IDs.

```clojure
(ns example.groups (:require [ncad.geometry :as g]))

(defmethod g/make-groups "Diameter" [_ {:keys [document]}]
  (mapv (fn [[d bars]] {:value (str d) :label (str d " mm")
                        :ids (mapv #(g/wire-id (:id %)) bars)})
        (group-by :diameter (:bars document))))
```

`cad-model` executes project commands and restores the document from the WAL. In both cases, `ncad.cad-model.command/compile-edit` uses the same restricted SCI environment with no access to the repository or OCC. Project recovery runs independently of `runtime`.

## Building scenes with cad-geometry

On the first build, the handler receives `{:kind :initial :after document}`. Subsequent builds receive `{:kind :update :before old :after new :edits [...]}`. It compares against the last successfully published scene, including when viewing history.

An attached program that defines `ncad.geometry/update-scene` must handle both `:initial` and `:update`. A `:default` method can cover either case. When an edit leaves geometry unchanged, the handler can return an empty patch `{}`. Programs that only provide reports can omit `update-scene`.

### One body and two instances

For the document `{:radius 5 :length 3000 :step 200}`, this example creates one bar and places it twice. Changing the spacing moves only the second instance. Changing the radius or length replaces the shared body.

```clojure
(ns client.geometry
  (:require [ncad.kernel :as tree]
            [ncad.geometry :as geometry]))

(defmethod geometry/update-scene :default [{:keys [kind after edits]}]
  (let [{:keys [radius length step]} after
        changed? (fn [fields]
                   (or (= kind :initial)
                       (some #(or (empty? (:path %)) (fields (first (:path %)))) edits)))]
    (cond-> {}
      (changed? #{:radius :length})
      (assoc-in [:bodies :put "bar"]
                (tree/make-entity
                  [:cylinder {:center [0 0 0] :normal [1 0 0] :radius radius :height length}]))
      (= kind :initial)
      (assoc-in [:instances :put "a"] {:body-id "bar"})
      (changed? #{:step})
      (assoc-in [:instances :put "b"]
                {:body-id "bar" :placement [1 0 0 0 1 0 0 0 1 0 step 0]}))))

```

Use `(geometry/open-scene! model project-id update-scene)` to open a scene subscribed to the model. Use `(geometry/open-preview! update-scene)` to supply snapshots explicitly. Both calls take the scene update function.

- `:bodies` stores local OCC bodies by string ID. A body with no instances stays in memory and is hidden.
- `:instances` stores instances by string ID. Each instance needs `:body-id`. The optional `:placement` contains three axes and an origin in millimeters. The default is the identity transform. Mesh and section order use `:order` (default 0), then the ID. Use `:source-id` for a string ID from imported data.
- Each collection has `:put` for additions and replacements and `:remove` for a set of IDs to delete. Omitted fields leave the existing values alone. An ID can appear only in one operation per collection.
- Remove both instances and the body in one update with `{:instances {:remove #{"a" "b"}} :bodies {:remove #{"bar"}}}`. If a reference to a missing body remains, the component rejects the entire update, releases temporary bodies, and keeps the previous scene available.


`ncad.diff/same?` includes metadata when comparing revisions. `ncad.diff/changes` describes changes to data and metadata using the same rules.

```clojure
[{:path [:slab :thickness] :before 200 :after 250}
 {:path [:slab] :meta-path [:drawing/group] :before :bottom :after :top}]
```

A missing `:before` indicates an addition. A missing `:after` indicates a removal. An explicit `nil` is a value. Sequences are compared by index, accounting for a common prefix and suffix when the length changes. Changes to set elements or to map key metadata produce a replacement of the whole collection. Use the edit list to select bodies to rebuild. The WAL stores command source.

### Scene meshes on disk

`(geometry/open-mesh-store! scene ".ncad/meshes/my-project" {:deflection 0.5 :angular-deflection 0.3})` writes the current scene and subscribes to later revisions. Give each scene its own directory and close the store before closing the scene.

`scene.json` contains the revision and a list of bodies with `id`, `entityId`, and a relative `mesh` path. `NCADMESH/1` packets under `meshes/` contain vertices and indices in local coordinates. Identical packets share a file. For instancing, `instances` contains 12-number matrices and `instanceIds` contains node IDs in the same order. When present, imported IDs are available in `sourceInstanceIds`. The example repository converts composite document IDs into strings with an `edn:` prefix before adding them to `:instances`. The manifest and drawing use the same instance IDs.

The store replaces the manifest atomically after writing every packet for the revision. Changes to placement matrices reuse the previous binary files. Readers of earlier manifests can still fetch their packets.

When exporting a rebuilt mesh, nCAD checks that an existing packet matches its content hash and atomically replaces a damaged packet. Recovery uses a saved manifest only when all referenced packets pass validation.

### Views, sections, and specifications

`drawing/draw` calls the `make-view` method and returns its Hiccup tree. The caller selects the scene. `:expected-revision` guards against a revision change during the request.

`cad-drawing` converts the view bounds to world coordinates. Within `geometry/with-targets`, the scene selects instances using those bounds and filters for one revision, preserving the original IDs and mesh indices. It copies each selected prototype once and releases the scene lock before applying instance placements and calling `make-view`. `cad-geometry` releases temporary bodies after constructing the tree, including on failure.

PostgreSQL stores named views in `ncad_views`, separately from the document. `:name` sets the label and `:method` selects a registered method. Multiple views can use the same method.

The method below builds a projection and overlays a section.

```clojure
(ns project.drawing
  (:require [ncad.drawing :refer [make-view]]
            [ncad.kernel :as kernel]))

(defmethod make-view "slab-section" [_ {:keys [targets view]}]
  [:drawing {}
   [:projection (kernel/project targets view)]
   [:section (kernel/section targets view)]])
```

The handler receives `:project-id`, a `:snapshot` with `:revision` and `:document`, `:view` settings, and a vector of `:targets`. Each body has a `:source` with `:body-id`, `:instance-id`, and `:instance-index`. The borrowed `:shape` is valid only during the call. Keep it within the handler and let `cad-geometry` close it, including on exceptions.

Within a kernel call, each pair of `:body-id` and `:instance-id` is unique. The kernel returns `:edges` with the original `:source` and exact plane-local `:curve`. The Y axis is `normal × x-axis`. Group filters preserve the original `:instance-index` for 3D highlighting.

A projection or section node can set `:layer`, `:stroke-width-mm`, and `:pick-priority`. Stroke width is in millimeters on paper. At crossing lines, the path with the higher `:pick-priority` wins. The default priority is zero.

```clojure
[:projection (assoc (kernel/project targets view)
                    :layer :outline :stroke-width-mm 0.25 :pick-priority 1)]
```

The specification component receives a snapshot with `:document` and `:revision`. Historical requests use code from the currently attached repository commit.

Define a method for each specification in your program's `specification.clj`.

```clojure
(ns project.specification
  (:require [ncad.specification :refer [make-specification]]))

(defmethod make-specification "Model summary" [_ {:keys [revision document]}]
  {:cells [["Model summary" nil]
           ["Revision" revision]
           ["Root elements" (count (:tree document))]]
   :merges [[0 0 1 2]]
   :formats [{:range [0 0 1 2] :style {:bold? true :align :center}}]})
```

A range is a zero-based `[row column row-count column-count]` vector. The top-left cell holds the value of a merged range, and the other cells contain `nil`. Formatting starts with `:default-style` and applies matching rules from `:formats` in order. To highlight objects in 3D, return `:row-targets` with one entry per row. For example, `{"bar-1" [0 2]}` selects two instances and `{"bar-1" nil}` selects the whole body.

Specification names become available after the program loads. The server calls the selected method on request. A method can call `(ncad.geometry/volume id)` to get a prototype's volume by string ID. Historical requests build the geometry from the requested revision's snapshot.

#### Leaders and data for DWG

`make-view` returns a tree of `[tag props & children]` nodes. The tag is a keyword, properties are a map, and children have the same structure. Vectors in properties contain data such as coordinates and IDs. The component checks that the structure, depth, and size allow the data to leave the call. The consumer defines the supported tags and what their properties mean.

```clojure
(ns project.drawing
  (:require [ncad.drawing :refer [make-view]]
            [ncad.kernel :as kernel]))

(defmethod make-view "reinforcement" [_ {:keys [targets view]}]
  [:drawing {}
   [:projection (kernel/project targets view)]
   [:line {:from [6200 8400] :to [6200 10200] :source-array-id "A17"
           :start {:kind :open-arrow} :end {:kind :open-arrow}}]
   [:dimension/linear {:id "edge" :axis :x :from [6000 8400] :to [6200 8400] :offset 7900}]
   [:leader {:id "A17/note" :source-array-id "A17"
             :anchor [6200 8400] :shelf-offset-mm [18 8]
             :above "2340 (10 pcs)" :below "spacing 200"}]])
```

`POST /api/projects/{id}/drawing` supports two values for `request.format`.

- `data` is the default. `drawing` contains the original tree, and `view` contains the plane, region dimensions, scale, filters, and effective style. JSON omits the leading colon on keywords and retains the namespace, as in `"dimension/linear"`. External clients can use the original points, IDs, and text to create editable DWG objects.
- `webgl` renders the tree in `cad-api`. `drawing` contains `positions`, `paths`, `graphics`, and `annotations`. Paper coordinates are in millimeters with Y pointing down. An unknown tag returns HTTP 422 with code `unsupported-drawing-node` and the tag name. Use `data` to retrieve such nodes.

To migrate an older handler, return nodes directly from `make-view` and extract repeated fragments into regular Clojure functions. The server has retired the `svg` response format. The browser renders a separate text layer over WebGL.

The web viewer supports `:drawing` and `:group` containers, `:section` and `:projection` geometry, the primitives `:line`, `:polyline`, `:polygon`, `:circle`, and `:text`, and the annotations below.

- `:dimension/linear` measures a distance along `:axis`. `:from`, `:to`, and the dimension line's `:offset` use model millimeters. Set `:text` to override the computed label. The drawing standard determines the end marks.
- `[:dimension/chain {} [:dimension/linear {...}] ...]` groups dimensions. The web viewer reserves positions with `:placement :fixed` first, then moves the other labels if they overlap. The original coordinates are available in `data`.
- `:leader` takes an `:anchor` point and a `:knee` at the start of the landing in model millimeters. You can use `:shelf-offset-mm` to specify a relative offset in paper millimeters. Set `:side :left` for a left-facing landing. Use `:below` to add text under it. The template groups bars by `:source-array-id` and reads spacing from `:step`.

To link an annotation to graphics, give it a unique string `:id`. The viewer includes the ID in `drawing.annotations` and in the primitives' `annotation-id`. Link a custom group of primitives with `[:group {:annotation {:id "A17" ...}} ...]`.

The landing fits the wider text line after applying the selected font and width factor, with 0.75 mm of padding on each side. The pure function `(text-width-mm text paper-style)` returns the adjusted text width. Use `:shelf-length-mm` to set an exact landing length. **Settings → Paper style** sets the font and width factor. For example, set `"paper-style":{"font-family":"Arial Narrow","text-width-factor":0.8}`. The defaults are Geist Mono and 1.0. Other choices include PT Sans, PT Sans Narrow, PT Serif, IBM Plex Mono, and Liberation Sans Narrow. Width scaling follows the text baseline, including on vertical dimensions. The browser uses installed Arial Narrow when available and falls back to Liberation Sans Narrow. The server returns the measurement font in `font-metrics-family` and effective settings in `paper-style`. Font licenses ship alongside the fonts. [Liberation Sans Narrow 1.07.5 sources](https://github.com/liberationfonts/liberation-sans-narrow/releases/tag/1.07.5) · [PT and IBM Plex on Google Fonts](https://github.com/google/fonts/tree/main/ofl)

In **Views and sections**, use **⋯ → Delete view** to delete the selected view or section, including the initial **Top view**, **Section A–A**, and **Section B–B**. After deleting the last view, create another with **+ View** or **+ Section**.

The **Drawing scale** menu shows the paper scale. Choose **Auto**, **1:25**, **1:50**, or **1:100**, or enter a denominator in **Custom scale** and click **Apply**. At 1:55, one millimeter on paper equals 55 mm in the model. Under **Settings**, **Paper style** sets text height, tick length, and arrow length in paper millimeters. A named view saves these settings alongside its region and filters. Drawings render in black on white. **View boundary** displays a dashed region outline. The browser remembers the checkbox setting.

External clients use the same `POST /api/projects/{id}/drawing` endpoint as the viewer. Get `buildId` and `revision` from the project.

```json
{"buildId":"<buildId>","revision":2,
 "request":{"name":"Section A–A","method":"section","format":"data","scale":50,"style":"gost",
            "paper-style":{"text-height-mm":2.5,"tick-length-mm":2,"arrow-length-mm":2},
            "plane":{"origin":[0,0,0],"normal":[0,-1,0],"x-axis":[1,0,0]},
            "width-mm":20000,"height-mm":12000,"depth":{"front":0,"back":400}}}
```

You can also pass the denominator in the URL as `/drawing?scale=50`. For a 20000 × 12000 mm region, the WebGL response's `drawing.paper-size-mm` contains [400, 240] at 1:50 and [200, 120] at 1:100. To export an earlier revision, add `"historical":true` at the same level as `buildId`.

`cad-model` stores snapshots in a single atom of the form `{project-id {:revision n :document state}}`. A running model implements four operations from the Lean contract. These are `create-project!`, `snapshot`, `transact!`, and `subscribe!`. A command receives the project map and returns an updated one. If the document changes, including nested metadata, the model writes the command to the WAL, publishes the snapshot, and sends `{:before snapshot :after snapshot}` to the project's subscribers. [Lean model contract](lean/NCad/Model.lean)

`cad-api` and `cad-geometry` share the Model protocol. The `libs/project` library also handles document validation and encoding edits from the editor. `cad-model` owns the WAL, runs commands, and publishes snapshots. `ncad.cad-model.interface` exposes the constructor. [Model protocol](libs/project/src/ncad/project.clj)

```clojure
(require '[com.stuartsierra.component :as component]
         '[ncad.cad-model.interface :refer [cad-model]]
         '[ncad.project :as model]
         '[ncad.postgres :as pg])

(def pg-config (pg/env-config))
(def cad (component/start (cad-model pg-config)))
(model/create-project! cad "floor" {:slabs []})
(def unsubscribe (model/subscribe! cad "floor" (fn [{:keys [before after]}]
                                                 (println (:revision before) "→" (:revision after)))))
(model/transact! cad "floor" "(fn [doc] (update doc :slabs conj {:id 1}))")
(model/snapshot cad "floor")
(model/snapshot cad "floor" 0)
(unsubscribe)
(component/stop cad)
```

`pg-config` holds the connection settings and workspace name. On restart with the same configuration, `snapshot` returns the last saved revision. It returns `nil` for an unknown project.

`(model/transact! model id source)` returns the project snapshot. If the document stays the same, it returns the previous snapshot and skips the WAL write.

```clojure
(model/transact! model id "(fn [d] (update d :n inc))"
                 {:base-revision 0 :transaction-id "increment-1"})
```

With options, the receipt contains `:revision` and `:duplicate?`. The first execution also returns `:snapshot`. The model checks for retries before comparing the base revision. It rejects a retry with the same ID and different source or base revision. Each project has its own lock. Concurrent requests run in lock acquisition order.

The HTTP journal includes successful commands, even when they leave the document intact. Failed commands return an error in the response. On startup, the server restores the journal from PostgreSQL. It keeps browsable rows and a retry index with request hashes and revision numbers in memory.

## Clojure style

The contributor instructions cover formatting, names, docstrings, and REPL examples. Use `cljfmt` to format Clojure code and `clj-kondo` for static analysis. [Contributor instructions](AGENTS.md)

Populate the linter cache from the repository root. Rerun the command after changing dependencies.

```sh
clojure -M:lint --lint "$(clojure -Spath -M:dev:test)" --dependencies --parallel --copy-configs
```

Run the following command to reproduce the **Clojure lint** CI check. Errors and warnings fail the check. It requires neither an OCCT build nor PostgreSQL.

```sh
clojure -M:lint --parallel --lint bases components dev libs deps.edn workspace.edn
```

Pass the files you changed to the checks. The commands below use the model interface as an example.

```sh
file=components/cad-model/src/ncad/cad_model/interface.clj
clojure -M:cljfmt fix "$file"
clojure -M:cljfmt check "$file"
clojure -M:lint --lint "$file"
```

Calva picks up `.cljfmt.edn` when you open the repository root. [Calva formatting configuration](https://calva.io/formatting/#providing-configuration-via-a-config-file)

Use zprint with `:set {:wrap? false}` to put each member of a long set literal on its own line. Use a zero-based input range to limit formatting to the intended form. [zprint settings](https://cljdoc.org/d/zprint/zprint/1.2.9/doc/zprint-reference)

```sh
file=components/cad-model/src/ncad/cad_model/command.clj
clojure -M:zprint '{:style :community :set {:wrap? false} :input {:range {:start 10 :end 10}}}' -w "$file"
```

## Verification

`clojure -M:dev:test` includes a cylinder section property test against OCCT. Malli generates 100 parameter sets, and test.check prints the seed and a reduced counterexample on failure.

The WAL and server tests need a running Docker daemon. They build `Dockerfile.postgres`, start test containers on free local ports, and remove them when finished. The development database can keep running.

- A cylinder section at any interior height produces one circle with the original center and radius.

```sh
clojure -M:poly check
clojure -M:verify
```

`:verify` requires Node.js 20 or 22+, npm, and Docker. It builds instrumented JNI, runs Clojure, C++, and JavaScript tests, and restores the regular JNI build.

| Language | What `:verify` checks | Report in `target/coverage/` |
| --- | --- | --- |
| Clojure | Measures all application namespaces. Requires 100% form coverage for components, the project, diff, and PostgreSQL libraries, and the cad-api namespaces listed in `dev/coverage_check.clj`. | `index.html` |
| C++ | Requires 100% function, line, region, and branch coverage of every header in `libs/cad-kernel/native`. | `native.json` |
| Java | JaCoCo measures coverage of nCAD classes called through JavaCPP. | `java/index.html`, `java.xml` |
| JavaScript | c8 measures web client modules, including those the tests did not import. | `javascript/index.html` |

To require 100% form and line coverage for all application Clojure code, run `clojure -M:verify --strict-clojure`. To run the functional tests on their own, use `clojure -M:dev:test`. The runner finds namespaces ending in `-test` under classpath `test` directories.

To use the standard Polylith test runner, build the kernel and run `clojure -M:poly test :all`.

### Project panes and data drafts

A project opens with one pane. Use **Split right** or **Split below** in its tab bar to open another tool. Each of the six tools can be visible once. Selecting an already visible tool swaps the two panes. Drag a divider or focus it and use the arrow keys to resize. The browser remembers the layout per project. The panes share the model revision and object selection.

The Data editor keeps drafts in IndexedDB. Editing in different tabs creates independent drafts. If several drafts are available, use **Saved drafts** to choose which one to recover. If another edit advances the revision, **Load latest revision** opens the server version and keeps the draft. **Apply saved draft to this revision** brings its text back for review. **Save** submits it with an expected revision.

### Offline cache maintenance

From this checkout, using the same database, schema and cache directories as the service:

```sh
clojure -M:dev -m ncad.cache-maintenance
# After stopping all nCAD processes using these directories:
clojure -M:dev -m ncad.cache-maintenance --apply
```

The first command lists candidates. The second removes mesh packets older than seven days from attached builds when their published scene no longer references them. Historical revisions regenerate their packets on demand. A missing manifest skips that build. Git keeps the commits named by the repository catalogue and every project attachment in the schema. Maintenance removes obsolete nCAD pins and asks Git to collect unreachable objects older than two weeks. Each database/schema must have its own cache directories.
