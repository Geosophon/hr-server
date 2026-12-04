"""Operator-only platform migration. No plaintext credential is read or exported.

Defaults to a read-only plan; --apply creates only the approved test login config.
"""
from pathlib import Path
import argparse
import json
import os
import subprocess
import time
import psycopg2
from psycopg2 import sql
from psycopg2.extras import RealDictCursor, Json

if __package__:
    from .database_config import database_target
else:
    from database_config import database_target

ROOT = Path(__file__).resolve().parents[2]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    source_client = int(os.environ["HR_WECOM_TEST_SOURCE_CLIENT"])
    realm_code = os.environ["HR_WECOM_TEST_REALM_CODE"]
    callback = os.environ["HR_WECOM_TEST_CALLBACK_URL"]
    # Existing operator configuration; subprocess output stays in memory.
    raw = subprocess.check_output(["ruby", "-ryaml", "-rjson", "-e",
        'c=YAML.load_file(ARGV[0]); puts JSON.generate(c.fetch("anyline").fetch("datasource"))',
        str(ROOT / "src/main/resources/app-dev.yml")], text=True)
    config = json.loads(raw)
    con = psycopg2.connect(**database_target(config),
        user=config["username"], password=config["password"],
        options="-c search_path=" + config["username"], connect_timeout=8)
    con.set_session(readonly=not args.apply)
    try:
        with con:
            with con.cursor(cursor_factory=RealDictCursor) as cur:
                cur.execute("select current_user as u,current_schema() as s")
                scope = cur.fetchone()
                assert scope["u"] == scope["s"] == config["username"], "wrong schema"
                if args.apply:
                    cur.execute("select pg_advisory_xact_lock(hashtext(%s))", ("hr-wecom-test-login",))
                cur.execute("select id,connection_id,tenant_id,client_code,application_id,agent_id,config_json,is_enabled from zz_ext_auth_client where id=%s" + (" for update" if args.apply else ""), (source_client,))
                source = cur.fetchone()
                assert source and source["is_enabled"] == 1 and source["tenant_id"] == "zz" and source["client_code"] == "hr" and str(source["agent_id"]) == "1000049"
                cur.execute("select id from zz_ext_connection where id=%s and tenant_id=%s and provider_type=%s and is_enabled=1", (source["connection_id"], "zz", "wecom"))
                assert cur.fetchone(), "source connection unavailable"
                cur.execute("select id from zz_ext_login_realm where realm_code=%s and tenant_id=%s and application_id=%s and is_enabled=1", (realm_code, "zz", "hr"))
                realm = cur.fetchone()
                assert realm, "HR application Realm unavailable"
                cur.execute("select id,auth_flow,callback_url from zz_ext_auth_client where connection_id=%s and client_code=%s", (source["connection_id"], "hr-test"))
                existing = cur.fetchone()
                if existing:
                    assert existing["auth_flow"] == "OAUTH_REDIRECT" and existing["callback_url"] == callback, "existing test config differs; review before changing"
                    print(json.dumps({"existing": True, "clientId": str(existing["id"]), "methodCode": "app_" + str(existing["id"]), "callback": callback}))
                    return
                cur.execute("select secret_type,cipher_text,key_id,cipher_version from zz_ext_credential where auth_client_id=%s and tenant_id=%s and is_enabled=1" + (" for share" if args.apply else ""), (source_client, "zz"))
                credentials = cur.fetchall()
                assert credentials, "source has no active credential"
                if not args.apply:
                    print(json.dumps({"operation": "create-test-login", "sourceClientId": str(source_client), "callback": callback, "credentialCount": len(credentials), "productionUnchanged": True}))
                    return
                # Match existing operator migration ID allocation; runtime IDs remain CloudClient-generated.
                sequence = int(time.time() * 1000) * 1000000
                def insert(table, values):
                    nonlocal sequence
                    sequence += 1
                    values = {"id": sequence, **values}
                    cur.execute(sql.SQL("insert into {} ({}) values ({})").format(sql.Identifier(table),
                        sql.SQL(",").join(map(sql.Identifier, values)),
                        sql.SQL(",").join(sql.Placeholder() for _ in values)), tuple(values.values()))
                    return sequence
                settings = source["config_json"] or {}
                if isinstance(settings, str):
                    settings = json.loads(settings or "{}")
                settings = {**settings, "loginEnabled": True, "apiCapabilities": []}
                client_id = insert("zz_ext_auth_client", {"connection_id": source["connection_id"], "tenant_id": "zz",
                    "client_code": "hr-test", "client_name": "HR智能招聘（测试登录）", "application_id": source["application_id"],
                    "agent_id": source["agent_id"], "auth_flow": "OAUTH_REDIRECT", "render_mode": "OAUTH_REDIRECT",
                    "callback_url": callback, "scope": "snsapi_base", "is_enabled": 1, "config_json": Json(settings)})
                for credential in credentials:
                    insert("zz_ext_credential", {"connection_id": source["connection_id"], "auth_client_id": client_id,
                        "tenant_id": "zz", **credential, "is_enabled": 1})
                insert("zz_tenant_external_application", {"tenant_id": "zz", "application_id": "hr", "connection_id": source["connection_id"],
                    "auth_client_id": client_id, "purposes": "LOGIN"})
                insert("zz_ext_login_method", {"realm_id": realm["id"], "connection_id": source["connection_id"], "auth_client_id": client_id,
                    "tenant_id": "zz", "method_code": "app_" + str(client_id), "display_name": "HR智能招聘（测试登录）", "display_order": 10, "is_enabled": 1})
                print(json.dumps({"created": True, "clientId": str(client_id), "methodCode": "app_" + str(client_id), "callback": callback}))
    finally:
        con.close()


if __name__ == "__main__":
    main()
