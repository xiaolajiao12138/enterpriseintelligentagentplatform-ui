# Python backend migration: identity and navigation implementation plan

**Goal:** Preserve Java behavior through the existing Vue frontend without switching the default backend until acceptance.

**Architecture:** Extend FastAPI in server-python alongside the unchanged Java baseline. Use the existing PostgreSQL schema, and test writes only on independent disposable databases initialized from the same fixtures.

**Tech Stack:** Java 21/Spring Boot, FastAPI, SQLAlchemy, psycopg, PostgreSQL, Vue/Vite.

**Spec:** server-python/MIGRATION.md, batch A and the approved phased migration.

## Global constraints
- Keep route methods, status codes, JSON field names and shapes, session/cookie rules, and permission semantics.
- Preserve current workspace edits; this copy has no Git metadata. Do not initialize Git, switch production, or run database migrations on configured data.

## Acceptance tasks
1. Capture Java and Python baseline contracts with verify_backend_public_contract.py and a new isolated comparison suite. Assert trace/request IDs, invalid login, expired and revoked sessions, and logout response or cookie semantics separately.
2. Extend server-python/controller/local_session.py and service/local_session.py for missing batch A local-session behavior. Verify first login bootstrap in an empty test database and no repeated bootstrap on a subsequent login. Compare persisted actor, assignment and session relationships.
3. Implement role writes in controller/local_session.py, service/roles.py and repository/roles.py, against Java RoleController and RoleService. Verify create/update, assignment, batch, revoke, validation, conflict and ordinary-user denial; compare resulting database state.
4. Complete service/navigation.py using the Java NavigationController and NavigationService as reference. Compare catalogs and menu IDs for administrators, ordinary staff with scoped access, and immediately after revocation. Do not grant extra access to make menus appear.
5. Complete directory, emergency and external ticket entries with test fixtures or local stand-ins, keeping production endpoints and credentials untouched. Review remaining identity mappings against Java; track uncovered cases rather than counting mocks as external integration verification.
6. Run the original Vue login, refresh, role changes, ordinary-user navigation and logout through a temporary proxy process configuration. Document test evidence and unresolved dependencies in server-python/MIGRATION.md and docs/CHANGELOG.md. Do not alter the default frontend proxy.

## Review focus
Expired vs revoked sessions; rejected role writes with no DB changes; active vs disabled role grants; inherited grants and their immediate removal; production integrations remaining disabled during acceptance.
