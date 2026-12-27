-- Zeno mobile account + cross-app project sync (Supabase Free-compatible schema).
-- Safe to apply more than once. Client apps use only the public anon key + user JWT.

create schema if not exists extensions;
create extension if not exists pgcrypto with schema extensions;

-- Supabase may already have pgcrypto installed in either public or extensions.
-- Resolve its actual schema once, then keep the helper's search_path fixed.
do $$
declare
    v_pgcrypto_schema text;
begin
    select n.nspname into v_pgcrypto_schema
      from pg_extension e join pg_namespace n on n.oid = e.extnamespace
      where e.extname = 'pgcrypto';
    if v_pgcrypto_schema is null then raise exception 'pgcrypto extension is required'; end if;
    execute format(
      'create or replace function public.zeno_sha256(p_value text) returns text language sql immutable security definer set search_path = pg_catalog, public as %L',
      'select encode(' || quote_ident(v_pgcrypto_schema) || '.digest(convert_to(p_value, ''UTF8''), ''sha256''), ''hex'')'
    );
end $$;
revoke all on function public.zeno_sha256(text) from public, anon, authenticated;

create table if not exists public.zeno_projects (
    id uuid primary key,
    owner_id uuid not null references auth.users(id) on delete cascade,
    title text not null default 'Nuovo progetto',
    shared_text text not null default '',
    beat_name text not null default '',
    beat_path text,
    beat_sha256 text,
    rec_snapshot_path text,
    rec_snapshot_sha256 text,
    start_snapshot_path text,
    start_snapshot_sha256 text,
    shared_hash text not null default '',
    revision bigint not null default 0 check (revision >= 0),
    is_deleted boolean not null default false,
    updated_at timestamptz not null default now(),
    created_at timestamptz not null default now()
);

create table if not exists public.zeno_project_versions (
    id uuid primary key default gen_random_uuid(),
    owner_id uuid not null references auth.users(id) on delete cascade,
    project_id uuid not null references public.zeno_projects(id) on delete cascade,
    revision bigint not null,
    base_revision bigint not null default 0,
    operation_id uuid not null,
    device_id uuid not null,
    source_app text not null check (source_app in ('rec','start')),
    title text not null,
    shared_text text not null default '',
    beat_name text not null default '',
    beat_path text,
    beat_sha256 text,
    snapshot_path text,
    snapshot_sha256 text,
    shared_hash text not null,
    is_deleted boolean not null default false,
    is_conflict boolean not null default false,
    created_at timestamptz not null default now(),
    constraint zeno_project_version_operation_unique unique (owner_id, operation_id),
    constraint zeno_project_version_revision_unique unique (project_id, revision)
);

-- Upgrade path from the earlier sync-preparation schema (which used lyrics/settings/deleted_at).
-- Old columns and old rows are retained; only the fields needed by the phone sync engine are added.
alter table public.zeno_projects add column if not exists shared_text text not null default '';
alter table public.zeno_projects add column if not exists beat_name text not null default '';
alter table public.zeno_projects add column if not exists beat_path text;
alter table public.zeno_projects add column if not exists beat_sha256 text;
alter table public.zeno_projects add column if not exists rec_snapshot_path text;
alter table public.zeno_projects add column if not exists rec_snapshot_sha256 text;
alter table public.zeno_projects add column if not exists start_snapshot_path text;
alter table public.zeno_projects add column if not exists start_snapshot_sha256 text;
alter table public.zeno_projects add column if not exists shared_hash text not null default '';
alter table public.zeno_projects add column if not exists is_deleted boolean not null default false;

do $$
begin
    if exists (select 1 from information_schema.columns where table_schema='public' and table_name='zeno_projects' and column_name='lyrics') then
        execute $sql$update public.zeno_projects set shared_text = coalesce(lyrics, '') where shared_text = '' and coalesce(lyrics, '') <> ''$sql$;
    end if;
    if exists (select 1 from information_schema.columns where table_schema='public' and table_name='zeno_projects' and column_name='deleted_at') then
        execute 'update public.zeno_projects set is_deleted = (deleted_at is not null) where is_deleted = false and deleted_at is not null';
    end if;
end $$;

-- Backfill the canonical shared hash for any rows created by the earlier preparation schema.
update public.zeno_projects
set shared_hash = public.zeno_sha256(
    coalesce(title,'Nuovo progetto') || chr(31) || coalesce(shared_text,'') || chr(31) ||
    coalesce(beat_name,'') || chr(31) || coalesce(beat_sha256,''))
where shared_hash = '';

create table if not exists public.zeno_assets (
    id uuid primary key default gen_random_uuid(),
    owner_id uuid not null references auth.users(id) on delete cascade,
    project_id uuid not null references public.zeno_projects(id) on delete cascade,
    version_id uuid not null references public.zeno_project_versions(id) on delete cascade,
    kind text not null check (kind in ('beat','rec_snapshot','start_snapshot')),
    storage_path text not null,
    file_name text,
    mime_type text,
    size_bytes bigint check (size_bytes is null or size_bytes >= 0),
    sha256 text not null,
    created_at timestamptz not null default now()
);

-- On an existing prototype database zeno_assets already exists with kind=(beat,voice).
-- Keep historic rows readable and allow immutable mobile revision assets going forward.
alter table public.zeno_assets add column if not exists version_id uuid references public.zeno_project_versions(id) on delete cascade;
alter table public.zeno_assets drop constraint if exists zeno_assets_kind_check;
alter table public.zeno_assets add constraint zeno_assets_kind_check
    check (kind in ('beat','voice','rec_snapshot','start_snapshot'));
create unique index if not exists zeno_asset_version_kind_path_uidx
    on public.zeno_assets(version_id, kind, storage_path);

create index if not exists zeno_projects_owner_updated_idx
    on public.zeno_projects(owner_id, updated_at desc);
create index if not exists zeno_versions_project_revision_idx
    on public.zeno_project_versions(owner_id, project_id, revision desc);
create index if not exists zeno_versions_conflicts_idx
    on public.zeno_project_versions(owner_id, is_conflict) where is_conflict;
create index if not exists zeno_assets_project_idx
    on public.zeno_assets(owner_id, project_id, created_at desc);

alter table public.zeno_projects enable row level security;
alter table public.zeno_project_versions enable row level security;
alter table public.zeno_assets enable row level security;

-- Idempotent owner-only read policies. Writes are performed by an authenticated, owner-checking RPC.
drop policy if exists "own projects" on public.zeno_projects;
drop policy if exists "own assets" on public.zeno_assets;
drop policy if exists "zeno projects owner read" on public.zeno_projects;
create policy "zeno projects owner read" on public.zeno_projects
    for select to authenticated using ((select auth.uid()) = owner_id);

drop policy if exists "zeno versions owner read" on public.zeno_project_versions;
create policy "zeno versions owner read" on public.zeno_project_versions
    for select to authenticated using ((select auth.uid()) = owner_id);

drop policy if exists "zeno assets owner read" on public.zeno_assets;
create policy "zeno assets owner read" on public.zeno_assets
    for select to authenticated using ((select auth.uid()) = owner_id);

grant select on public.zeno_projects, public.zeno_project_versions, public.zeno_assets to authenticated;
revoke insert, update, delete on public.zeno_projects, public.zeno_project_versions, public.zeno_assets from anon, authenticated;

-- One serialized commit per project. A stale base_revision is not discarded: its uploaded files and
-- complete immutable version are retained, and is_conflict=true marks the branch for recovery.
-- Replace earlier development signatures when this migration is re-applied.
drop function if exists public.zeno_commit_project_version(uuid,bigint,uuid,uuid,text,text,text,text,text,text,text,text,text,boolean);
drop function if exists public.zeno_commit_project_version(uuid,bigint,uuid,uuid,text,text,text,text,text,text,text,text,text,boolean,boolean,boolean);
drop function if exists public.zeno_commit_project_version(uuid,bigint,uuid,uuid,text,text,text,text,text,text,text,text,text,boolean,boolean,boolean,boolean);
drop function if exists public.zeno_commit_project_version(uuid,bigint,uuid,uuid,text,text,text,text,text,text,text,text,text,boolean,boolean,boolean,boolean,boolean);

create or replace function public.zeno_commit_project_version(
    p_project_id uuid,
    p_base_revision bigint,
    p_operation_id uuid,
    p_device_id uuid,
    p_source_app text,
    p_title text,
    p_shared_text text,
    p_beat_name text,
    p_beat_path text,
    p_beat_sha256 text,
    p_snapshot_path text,
    p_snapshot_sha256 text,
    p_shared_hash text,
    p_update_shared boolean,
    p_update_beat boolean,
    p_clear_beat boolean,
    p_conflict_only boolean,
    p_is_deleted boolean
) returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, public, auth, pg_temp
as $$
declare
    v_owner uuid := auth.uid();
    v_head public.zeno_projects%rowtype;
    v_revision bigint;
    v_conflict boolean;
    v_tombstone_wins boolean;
    v_version_id uuid;
    v_existing public.zeno_project_versions%rowtype;
    v_kind text;
    v_title text;
    v_shared_text text;
    v_beat_name text;
    v_beat_path text;
    v_beat_sha256 text;
    v_shared_hash text;
    v_snapshot_path text;
    v_snapshot_sha256 text;
begin
    if v_owner is null then raise exception 'authentication required'; end if;
    if p_source_app not in ('rec','start') then raise exception 'invalid source app'; end if;
    if p_project_id is null or p_operation_id is null or p_device_id is null then
        raise exception 'missing project or operation identifiers';
    end if;
    if (p_beat_path is null) <> (p_beat_sha256 is null) then
        raise exception 'beat path and SHA-256 must be supplied together';
    end if;
    if (p_snapshot_path is null) <> (p_snapshot_sha256 is null) then
        raise exception 'snapshot path and SHA-256 must be supplied together';
    end if;
    if p_beat_path is not null and
       left(p_beat_path, length(v_owner::text || '/' || p_project_id::text || '/shared/'))
           <> v_owner::text || '/' || p_project_id::text || '/shared/' then
        raise exception 'invalid beat storage path';
    end if;
    if p_snapshot_path is not null and
       left(p_snapshot_path, length(v_owner::text || '/' || p_project_id::text || '/' || p_source_app || '/'))
           <> v_owner::text || '/' || p_project_id::text || '/' || p_source_app || '/' then
        raise exception 'invalid snapshot storage path';
    end if;
    if coalesce(p_clear_beat,false) and not coalesce(p_update_beat,false) then
        raise exception 'clear beat requires update beat';
    end if;

    -- An operation UUID is derived deterministically by the mobile client. Retrying after a lost
    -- HTTP response returns the committed revision instead of inserting a duplicate version.
    select * into v_existing
      from public.zeno_project_versions
      where owner_id = v_owner and operation_id = p_operation_id;
    if found then
        select * into v_head from public.zeno_projects
          where id = p_project_id and owner_id = v_owner;
        if found then
            return jsonb_build_object('revision', v_head.revision, 'conflict', v_existing.is_conflict,
                                      'duplicate', true, 'shared_hash', v_head.shared_hash);
        end if;
        return jsonb_build_object('revision', v_existing.revision, 'conflict', v_existing.is_conflict,
                                  'duplicate', true, 'shared_hash', v_existing.shared_hash);
    end if;

    insert into public.zeno_projects(id, owner_id, revision)
      values (p_project_id, v_owner, 0)
      on conflict (id) do nothing;

    select * into v_head
      from public.zeno_projects
      where id = p_project_id and owner_id = v_owner
      for update;
    if not found then raise exception 'project not found or not owned by current user'; end if;

    v_tombstone_wins := v_head.is_deleted and not coalesce(p_is_deleted,false);
    v_conflict := coalesce(p_base_revision, 0) <> v_head.revision or v_tombstone_wins or coalesce(p_conflict_only,false);
    v_revision := v_head.revision + 1;

    -- Shared text/title and beat bytes are independent storage lanes. Updates leave untouched lanes
    -- at the head read under the row lock, even when this operation's base revision is stale.
    if coalesce(p_update_shared, false) then
        v_title := coalesce(nullif(p_title,''),'Nuovo progetto');
        v_shared_text := coalesce(p_shared_text,'');
        v_beat_name := coalesce(p_beat_name,'');
    else
        v_title := v_head.title;
        v_shared_text := v_head.shared_text;
        v_beat_name := v_head.beat_name;
    end if;

    if coalesce(p_update_beat,false) then
        if coalesce(p_clear_beat,false) then
            v_beat_path := null;
            v_beat_sha256 := null;
        elsif p_beat_path is not null then
            v_beat_path := p_beat_path;
            v_beat_sha256 := p_beat_sha256;
        else
            v_beat_path := v_head.beat_path;
            v_beat_sha256 := v_head.beat_sha256;
        end if;
    else
        v_beat_path := v_head.beat_path;
        v_beat_sha256 := v_head.beat_sha256;
    end if;

    -- Must exactly match the mobile UTF-8 SHA-256 input: title, unit-separator, text,
    -- unit-separator, beat name, unit-separator, beat SHA-256 (or empty string).
    v_shared_hash := public.zeno_sha256(
        v_title || chr(31) || v_shared_text || chr(31) || v_beat_name || chr(31) || coalesce(v_beat_sha256,''));

    if p_source_app = 'rec' then
        v_snapshot_path := coalesce(p_snapshot_path, v_head.rec_snapshot_path);
        v_snapshot_sha256 := coalesce(p_snapshot_sha256, v_head.rec_snapshot_sha256);
    else
        v_snapshot_path := coalesce(p_snapshot_path, v_head.start_snapshot_path);
        v_snapshot_sha256 := coalesce(p_snapshot_sha256, v_head.start_snapshot_sha256);
    end if;

    -- Every revision keeps an immutable reference to the effective shared assets and its app lane.
    -- A stale attempt racing a tombstone is recorded as a conflict but cannot revive the project head.
    insert into public.zeno_project_versions(
      owner_id, project_id, revision, base_revision, operation_id, device_id, source_app,
      title, shared_text, beat_name, beat_path, beat_sha256, snapshot_path,
      snapshot_sha256, shared_hash, is_deleted, is_conflict
    ) values (
      v_owner, p_project_id, v_revision, coalesce(p_base_revision,0), p_operation_id, p_device_id, p_source_app,
      v_title, v_shared_text, v_beat_name, v_beat_path, v_beat_sha256, v_snapshot_path,
      v_snapshot_sha256, v_shared_hash, coalesce(p_is_deleted,false), v_conflict
    ) returning id into v_version_id;

    if v_beat_path is not null and v_beat_sha256 is not null then
      insert into public.zeno_assets(owner_id, project_id, version_id, kind, storage_path, file_name, mime_type, sha256)
      values (v_owner, p_project_id, v_version_id, 'beat', v_beat_path,
        split_part(v_beat_path,'/',array_length(string_to_array(v_beat_path,'/'),1)),
        'application/octet-stream', v_beat_sha256)
      on conflict (version_id, kind, storage_path) do nothing;
    end if;
    if v_snapshot_path is not null and v_snapshot_sha256 is not null then
      v_kind := case when p_source_app = 'rec' then 'rec_snapshot' else 'start_snapshot' end;
      insert into public.zeno_assets(owner_id, project_id, version_id, kind, storage_path, file_name, mime_type, sha256)
      values (v_owner, p_project_id, v_version_id, v_kind, v_snapshot_path, 'project-snapshot.zip', 'application/zip', v_snapshot_sha256)
      on conflict (version_id, kind, storage_path) do nothing;
    end if;

    if v_tombstone_wins or coalesce(p_conflict_only,false) then
        -- Conflict-only versions are durable recovery points, not winners. They advance the revision
        -- sequence while leaving the canonical head (including tombstones) untouched.
        update public.zeno_projects set revision = v_revision, updated_at = now(), is_deleted = v_head.is_deleted
        where id = p_project_id and owner_id = v_owner;
    else
        update public.zeno_projects set
          title = v_title,
          shared_text = v_shared_text,
          beat_name = v_beat_name,
          beat_path = v_beat_path,
          beat_sha256 = v_beat_sha256,
          rec_snapshot_path = case when p_source_app = 'rec' then v_snapshot_path else rec_snapshot_path end,
          rec_snapshot_sha256 = case when p_source_app = 'rec' then v_snapshot_sha256 else rec_snapshot_sha256 end,
          start_snapshot_path = case when p_source_app = 'start' then v_snapshot_path else start_snapshot_path end,
          start_snapshot_sha256 = case when p_source_app = 'start' then v_snapshot_sha256 else start_snapshot_sha256 end,
          shared_hash = v_shared_hash,
          revision = v_revision,
          is_deleted = coalesce(p_is_deleted,false),
          updated_at = now()
        where id = p_project_id and owner_id = v_owner;
    end if;

    return jsonb_build_object('revision', v_revision, 'conflict', v_conflict, 'duplicate', false,
                              'shared_hash', case when v_tombstone_wins or coalesce(p_conflict_only,false)
                                                  then v_head.shared_hash else v_shared_hash end);
end;
$$;

revoke all on function public.zeno_commit_project_version(uuid,bigint,uuid,uuid,text,text,text,text,text,text,text,text,text,boolean,boolean,boolean,boolean,boolean) from public, anon;
grant execute on function public.zeno_commit_project_version(uuid,bigint,uuid,uuid,text,text,text,text,text,text,text,text,text,boolean,boolean,boolean,boolean,boolean) to authenticated;

-- Private Storage. Paths must begin with auth.uid(): <user>/<project>/<area>/<immutable-file>.
alter table storage.objects enable row level security;
insert into storage.buckets(id, name, public, file_size_limit)
values ('zeno-private', 'zeno-private', false, 50000000)
-- allowed_mime_types = null: a bucket created by hand with a MIME
-- restriction must not reject snapshot/beat uploads forever.
on conflict (id) do update set public = false, file_size_limit = 50000000,
    allowed_mime_types = null;

drop policy if exists "zeno private select own" on storage.objects;
create policy "zeno private select own" on storage.objects
    for select to authenticated
    using (bucket_id = 'zeno-private' and (storage.foldername(name))[1] = (select auth.uid())::text);

drop policy if exists "zeno private insert own" on storage.objects;
create policy "zeno private insert own" on storage.objects
    for insert to authenticated
    with check (bucket_id = 'zeno-private' and (storage.foldername(name))[1] = (select auth.uid())::text);

drop policy if exists "zeno private update own" on storage.objects;
create policy "zeno private update own" on storage.objects
    for update to authenticated
    using (bucket_id = 'zeno-private' and (storage.foldername(name))[1] = (select auth.uid())::text)
    with check (bucket_id = 'zeno-private' and (storage.foldername(name))[1] = (select auth.uid())::text);

drop policy if exists "zeno private delete own" on storage.objects;
create policy "zeno private delete own" on storage.objects
    for delete to authenticated
    using (bucket_id = 'zeno-private' and (storage.foldername(name))[1] = (select auth.uid())::text);
