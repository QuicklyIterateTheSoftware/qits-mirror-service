-- The Go module proxy (qits-3107): the GO_PROXY type and the three tables qits-registries-go maps.
--
-- The tables follow the library entities (GoModuleFile, GoModuleVersion, GoProxyDocument), in the
-- same spelling qits-artifacts uses for its own copy, so a row means the same in both databases.
-- go_module_version is the hosted side's publish lock and stays empty here; it is created anyway,
-- because the entity is mapped on this persistence unit and a mapped entity with no table fails
-- late (V1's reason for artifact_record).

-- THE CHECK CONSTRAINT GROWS BY GO_PROXY ONLY. V1's rule holds: the constraint and the registered
-- profiles are one set. GoModulesProfile (hosted) is excluded from bean discovery in
-- application.properties, so GO_MODULES is not a key this database accepts either.
alter table artifact_repository drop constraint ck_artifact_repository_type;
alter table artifact_repository add constraint ck_artifact_repository_type
    check (type in ('NPM_PROXY','MAVEN_PROXY','OCI_MIRROR','GO_PROXY'));

-- One file of one module version: its .info, .mod or .zip. Each is immutable, so a proxy caches it
-- forever (until eviction). The module path and version are stored decoded (real case).
-- go_mod_sha256 is set on a hosted .zip only; a cached row leaves it null.
create table go_module_file (
    repository varchar(255) not null,
    module_path varchar(1024) not null,
    version varchar(255) not null,
    kind varchar(8) not null,
    blob_id varchar(64) not null,
    size_bytes bigint not null,
    created_at timestamp(6) with time zone not null,
    go_mod_sha256 varchar(64),
    accessed_at timestamp(6) with time zone,
    primary key (repository, module_path, version, kind)
);

-- The hosted side's per-version publish lock. Nothing in this service writes it.
create table go_module_version (
    repository varchar(255) not null,
    module_path varchar(1024) not null,
    version varchar(255) not null,
    created_at timestamp(6) with time zone not null,
    primary key (repository, module_path, version)
);

-- The two documents that change upstream, @v/list and @latest, cached on a TTL
-- (qits.artifacts.go.proxy.document-ttl) and revalidated with etag / last_modified. maven's
-- maven_proxy_metadata pattern.
create table go_proxy_document (
    repository varchar(255) not null,
    module_path varchar(1024) not null,
    name varchar(8) not null,
    doc text not null,
    etag varchar(255),
    last_modified varchar(255),
    fetched_at timestamp(6) with time zone not null,
    primary key (repository, module_path, name)
);

create index idx_go_module_file_repository_accessed on go_module_file (repository, accessed_at);

alter table go_module_file
    add constraint fk_go_module_file_repository foreign key (repository) references artifact_repository (name);
alter table go_module_version
    add constraint fk_go_module_version_repository foreign key (repository) references artifact_repository (name);
alter table go_proxy_document
    add constraint fk_go_proxy_document_repository foreign key (repository) references artifact_repository (name);
