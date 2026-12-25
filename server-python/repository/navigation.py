from sqlalchemy import text


# Mirrors the Java bundle/menu query: any active bundle action confers its menus,
# but only for an effective user or organization grant.
INPUTS = text("""
    WITH RECURSIVE org_tree(id, parent_id, path) AS (
        SELECT o.id::text, o.parent_id::text, ARRAY[o.id::text]
        FROM newplatform.iam_org o
        WHERE o.id = ANY(CAST(:org_ids AS text[]))
          AND o.enabled AND o.directory_present AND o.synced_at IS NOT NULL AND o.status_cd='VALID'
        UNION ALL
        SELECT p.id::text, p.parent_id::text, t.path || p.id::text
        FROM org_tree t JOIN newplatform.iam_org p ON p.id=t.parent_id
        WHERE p.enabled AND p.directory_present AND p.synced_at IS NOT NULL AND p.status_cd='VALID'
          AND NOT p.id::text = ANY(t.path)
    ), grants AS (
        SELECT g.bundle_id, g.subject_type, g.subject_user_id, g.subject_org_id, g.org_scope
        FROM newplatform.auth_bundle_grant g
        WHERE g.status_cd='VALID' AND EXISTS (
            SELECT 1 FROM newplatform.auth_bundle_grant_action a
            WHERE a.grant_id=g.id AND a.status_cd='VALID'
        )
        UNION ALL
        SELECT rb.bundle_id, g.subject_type, g.subject_user_id, g.subject_org_id, g.org_scope
        FROM newplatform.auth_role_assignment g
        JOIN newplatform.auth_role r ON r.id=g.role_id AND r.enabled AND r.status_cd='VALID'
        JOIN newplatform.auth_role_bundle rb ON rb.role_id=r.id AND rb.status_cd='VALID'
        WHERE g.status_cd='VALID' AND EXISTS (
            SELECT 1 FROM newplatform.auth_role_bundle_action a
            WHERE a.role_id=r.id AND a.bundle_id=rb.bundle_id AND a.status_cd='VALID'
        )
    )
    SELECT ARRAY(
        SELECT DISTINCT m.menu_id FROM grants g
        JOIN newplatform.auth_resource_bundle b ON b.id=g.bundle_id AND b.status_cd='VALID'
        JOIN newplatform.auth_bundle_menu m ON m.bundle_id=b.id AND m.status_cd='VALID'
        WHERE (g.subject_type='USER' AND g.subject_user_id=:user_id AND EXISTS (
            SELECT 1 FROM newplatform.iam_user u WHERE u.id=g.subject_user_id
              AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')
              AND u.enabled AND u.status_cd='VALID'
        )) OR (g.subject_type='ORG' AND EXISTS (
            SELECT 1 FROM org_tree t WHERE t.id=g.subject_org_id
              AND (g.org_scope='SUBTREE' OR (g.org_scope='SELF' AND cardinality(t.path)=1))
        ))
    ) AS menu_ids, ARRAY(
        SELECT DISTINCT resource_type FROM newplatform.asset_resource
        WHERE status_cd='VALID' AND owner_principal_id=:user_id
    ) AS owned_types
""")


def navigation_inputs(engine, actor):
    with engine.connect() as connection:
        row = connection.execute(INPUTS, {
            'user_id': actor['userId'], 'org_ids': actor['orgIds'],
        }).one()
        return row.menu_ids, row.owned_types
