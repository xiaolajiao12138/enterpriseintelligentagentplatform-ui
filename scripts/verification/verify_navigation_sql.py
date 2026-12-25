"""Compare Java and Python navigation SQL on a disposable Linux PostgreSQL cluster.

Run from any directory: python scripts/verification/verify_navigation_sql.py --pg-bin /path/to/bin
Requires PostgreSQL binaries, SQLAlchemy and psycopg. Uses no project credentials.
"""
import argparse
from pathlib import Path
import re
import secrets
import socket
from subprocess import run
from tempfile import TemporaryDirectory

from sqlalchemy import URL, create_engine, text


def sql_block(content, name):
    pattern = rf'<(?:sql|select) id="{re.escape(name)}"[^>]*>(.*?)</(?:sql|select)>'
    return re.search(pattern, content, re.S)[1].strip()


def navigation_queries(project):
    mapper = project / 'server/src/main/resources/mapper/access'
    access = (mapper / 'AccessMapper.xml').read_text(encoding='utf-8')
    menus = (mapper / 'BundleMenuMapper.xml').read_text(encoding='utf-8')
    python_source = (project / 'server-python/repository/navigation.py').read_text(encoding='utf-8')
    python_query = re.search(r'INPUTS = text\("""(.*?)"""\)', python_source, re.S)[1]
    # Render the two MyBatis org-list fragments with a bound PostgreSQL array.
    org_tree = re.sub(r'<choose>.*?</choose>', 'SELECT unnest(CAST(:org_ids AS text[])) AS id',
                      sql_block(access, 'OrgTree'), flags=re.S)
    match = re.sub(r'<choose>.*?</choose>', 'AND g.subject_org_id=ANY(CAST(:org_ids AS text[]))',
                   sql_block(access, 'SubjectMatch'), flags=re.S)
    java = sql_block(menus, 'effectiveMenuIds')
    for name, value in {
        'OrgTree': org_tree,
        'EffectiveBundleActions': sql_block(access, 'EffectiveBundleActions'),
        'SubjectMatch': match,
    }.items():
        java, count = re.subn(rf'<include refid="[^"]*{name}"\s*/>', lambda _: value, java)
        if count != 1:
            raise ValueError(f'Expected one MyBatis reference for {name}')
    return (text(python_query), text(java.replace('#{userId}', ':user_id')),
            text(sql_block(access, 'ownedResourceTypes').replace('#{userId}', ':user_id')))


FIXTURE = """
CREATE SCHEMA newplatform;
SET search_path TO newplatform;
CREATE TABLE iam_org(id varchar PRIMARY KEY,parent_id varchar,enabled boolean,directory_present boolean,synced_at timestamptz,status_cd text);
CREATE TABLE iam_user(id varchar PRIMARY KEY,enabled boolean,profile_synced_at timestamptz,profile_source text,status_cd text);
CREATE TABLE auth_bundle_grant(id varchar PRIMARY KEY,bundle_id varchar,subject_type text,subject_user_id varchar,subject_org_id varchar,org_scope text,status_cd text);
CREATE TABLE auth_bundle_grant_action(grant_id varchar,status_cd text);
CREATE TABLE auth_role_assignment(role_id varchar,subject_type text,subject_user_id varchar,subject_org_id varchar,org_scope text,status_cd text);
CREATE TABLE auth_role(id varchar PRIMARY KEY,enabled boolean,status_cd text);
CREATE TABLE auth_role_bundle(role_id varchar,bundle_id varchar,status_cd text);
CREATE TABLE auth_role_bundle_action(role_id varchar,bundle_id varchar,status_cd text);
CREATE TABLE auth_resource_bundle(id varchar PRIMARY KEY,status_cd text);
CREATE TABLE auth_bundle_menu(bundle_id varchar,menu_id varchar,status_cd text);
CREATE TABLE asset_resource(resource_type text,owner_principal_id varchar,status_cd text);
INSERT INTO iam_org VALUES ('parent',null,true,true,now(),'VALID'),('child','parent',true,true,now(),'VALID');
INSERT INTO iam_user VALUES ('employee',true,now(),'LOCAL','VALID');
INSERT INTO auth_resource_bundle VALUES ('direct','VALID'),('role','VALID'),('hidden','VALID');
INSERT INTO auth_bundle_menu VALUES ('direct','files','VALID'),('role','personal','VALID'),('hidden','operations','VALID');
INSERT INTO auth_bundle_grant VALUES ('g1','direct','USER','employee',null,null,'VALID'),('g2','hidden','ORG',null,'parent','SELF','VALID');
INSERT INTO auth_bundle_grant_action VALUES ('g1','VALID'),('g2','VALID');
INSERT INTO auth_role VALUES ('staff',true,'VALID');
INSERT INTO auth_role_assignment VALUES ('staff','ORG',null,'parent','SUBTREE','VALID');
INSERT INTO auth_role_bundle VALUES ('staff','role','VALID');
INSERT INTO auth_role_bundle_action VALUES ('staff','role','VALID');
INSERT INTO asset_resource VALUES ('AGENT','employee','VALID'),('GRAPH','another','VALID'),('MODEL','employee','DELETED');;

     ALTER TABLE newplatform.auth_bundle_grant ADD COLUMN granted_by varchar, ADD COLUMN created_at timestamptz;
     ALTER TABLE newplatform.auth_role_assignment ADD COLUMN id varchar, ADD COLUMN granted_by varchar, ADD COLUMN created_at timestamptz;
     ALTER TABLE newplatform.auth_role ADD COLUMN name varchar;
     ALTER TABLE newplatform.auth_bundle_grant_action ADD COLUMN action_code varchar;
     ALTER TABLE newplatform.auth_role_bundle_action ADD COLUMN action_code varchar;
"""


def pg(bin_dir, *args):
    completed = run([str(bin_dir / args[0]), *map(str,args[1:])],
                    capture_output=True, text=True, timeout=30)
    if completed.returncode:
        raise RuntimeError(completed.stderr or completed.stdout)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pg-bin', type=Path, required=True, help='Path containing initdb and pg_ctl')
    bin_dir = parser.parse_args().pg_bin.resolve()
    project = Path(__file__).resolve().parents[2]
    new_query, java_query, java_owned = navigation_queries(project)
    with TemporaryDirectory(prefix='newplatform-native-',dir='/tmp') as temp:
        root = Path(temp).resolve()
        data = root/'data'
        pw = root/'password'
        password = secrets.token_urlsafe(32)
        pw.write_text(password+'\n', encoding='ascii')
        try:
            pg(bin_dir, 'initdb', '-D', data, '--username=fixture', '--auth=scram-sha-256',
               '--encoding=UTF8', '--no-locale', '--pwfile='+str(pw))
        finally:
            pw.unlink(missing_ok=True)
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0))
            port = sock.getsockname()[1]
        try:
            pg(bin_dir, 'pg_ctl', '-D', data, '-w', '-t', '15', '-l', root/'postgres.log',
               '-o', f"-h 127.0.0.1 -p {port} -c unix_socket_directories=''", 'start')
            db = create_engine(URL.create('postgresql+psycopg', username='fixture',
                                          database='postgres', password=password, host='127.0.0.1', port=port))
            try:
                with db.begin() as c:
                    assert Path(c.exec_driver_sql('SHOW data_directory').scalar_one()).resolve() == data
                    assert c.exec_driver_sql("SHOW listen_addresses").scalar_one() == '127.0.0.1'
                    c.exec_driver_sql(FIXTURE)
                    print('PRIVATE NATIVE POSTGRES:', c.exec_driver_sql("SHOW server_version").scalar_one())
                def check(label,user,orgs,menu,owned):
                    p={'user_id':user,'org_ids':orgs}
                    with db.connect() as c:
                        row=c.execute(new_query,p).one()
                        jmenu=c.execute(java_query,p).scalars().all()
                        jowned=c.execute(java_owned,p).scalars().all()
                    assert sorted(row.menu_ids) == sorted(jmenu) == menu, label
                    assert sorted(row.owned_types) == sorted(jowned) == owned, label
                    print('PASS:',label)
                check('personal + inherited grants; excludes ancestor SELF','employee',['child'],['files','personal'],['AGENT'])
                check('direct SELF and inherited eligibility','employee',['parent'],['files','operations','personal'],['AGENT'])
                check('no organization','employee',[],['files'],['AGENT'])
                check('another owner','another',[],[],['GRAPH'])
                with db.begin() as c:
                    c.exec_driver_sql("UPDATE newplatform.auth_bundle_grant_action SET status_cd='DELETED' WHERE grant_id='g1'; UPDATE newplatform.auth_role SET enabled=false WHERE id='staff'")
                check('revoked grant and disabled role','employee',['child'],[],['AGENT'])
                with db.begin() as c:
                    c.exec_driver_sql("UPDATE newplatform.iam_org SET enabled=false WHERE id='parent'; UPDATE newplatform.auth_role SET enabled=true WHERE id='staff'")
                check('disabled ancestor','employee',['child'],[],['AGENT'])
            finally:
                db.dispose()
        except Exception:
            log = root/'postgres.log'
            if log.exists():
                print(log.read_text()[-4000:])
            raise
        finally:
            if (data/'postmaster.pid').exists():
                pg(bin_dir, 'pg_ctl', '-D', data, '-w', '-m', 'fast', 'stop')
    print('Verified shutdown and temporary directory cleanup.')


if __name__ == '__main__':
    main()
