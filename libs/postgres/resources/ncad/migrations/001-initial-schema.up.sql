CREATE TABLE ncad_project_wal (
    workspace text NOT NULL,
    id bigint GENERATED ALWAYS AS IDENTITY,
    record_edn text NOT NULL,
    PRIMARY KEY (workspace, id)
);
--;;
CREATE TABLE ncad_project_settings (
    workspace text NOT NULL,
    project_id text NOT NULL,
    version integer NOT NULL,
    definition text NOT NULL,
    PRIMARY KEY (workspace, project_id)
);
--;;
CREATE TABLE ncad_views (
    workspace text NOT NULL,
    project_id text NOT NULL,
    id text NOT NULL,
    version integer NOT NULL,
    definition text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace, project_id, id)
);
--;;
CREATE TABLE ncad_focus_boxes (
    workspace text NOT NULL,
    project_id text NOT NULL,
    id text NOT NULL,
    version integer NOT NULL,
    definition text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace, project_id, id)
);
--;;
CREATE TABLE ncad_git_repositories (
    workspace text NOT NULL,
    repository_id text NOT NULL,
    name text NOT NULL,
    remote text NOT NULL,
    branch text NOT NULL,
    directory text NOT NULL,
    commit_sha text NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}([0-9a-f]{24})?$'),
    PRIMARY KEY (workspace, repository_id)
);
--;;
CREATE TABLE ncad_project_git (
    workspace text NOT NULL,
    project_id text NOT NULL,
    repository_id text NOT NULL,
    commit_sha text NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}([0-9a-f]{24})?$'),
    build_id text NOT NULL,
    PRIMARY KEY (workspace, project_id),
    FOREIGN KEY (workspace, repository_id)
        REFERENCES ncad_git_repositories (workspace, repository_id)
);
