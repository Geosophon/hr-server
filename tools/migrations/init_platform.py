"""Operator migration runner; business runtime database access remains Anyline."""
from pathlib import Path
import argparse, json, time
import psycopg2
import yaml
from psycopg2 import sql
from psycopg2.extras import Json

if __package__:
    from .database_config import database_target
else:
    from database_config import database_target

ROOT = Path(__file__).resolve().parents[2]
CONFIG = yaml.safe_load((ROOT / "src/main/resources/app-dev.yml").read_text())
# Full system pages are registered through system_components.py after bootstrap.
# Bootstrap only owns dashboard/portal and platform application metadata.
MENUS = []


def connect(c):
    return psycopg2.connect(**database_target(c),
        user=c["username"], password=c["password"], options="-c search_path=" + c["username"], connect_timeout=8)


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--apply", action="store_true")
    opts = args.parse_args()
    connection = connect(CONFIG["anyline"]["datasource"])
    created = []
    base = int(time.time() * 1000) * 1000000
    seq = 0
    def next_id():
        nonlocal seq
        seq += 1
        return base + seq
    with connection:
        with connection.cursor() as cur:
            cur.execute("select current_user, current_schema()")
            expected_user = CONFIG["anyline"]["datasource"]["username"]
            assert cur.fetchone() == (expected_user, expected_user)
            cur.execute("select tenant_id from zz_tenant where tenant_id=%s", ("zz",))
            assert cur.fetchone(), "Existing tenant zz missing"
            cur.execute("select application_id from zz_application where application_id=%s", ("default",))
            assert cur.fetchone(), "Existing default missing"
            if opts.apply:
                cur.execute("select pg_advisory_xact_lock(hashtext(%s))", ("hr-bootstrap",))
                def insert(table, record, keys):
                    cur.execute(sql.SQL("select id from {} where {}").format(sql.Identifier(table),
                        sql.SQL(" and ").join(sql.SQL("{}=%s").format(sql.Identifier(k)) for k in keys)),
                        tuple(record[k] for k in keys))
                    row = cur.fetchone()
                    if row: return row[0]
                    record = {"id": next_id(), **record}
                    cur.execute(sql.SQL("insert into {} ({}) values ({})").format(sql.Identifier(table),
                        sql.SQL(",").join(map(sql.Identifier, record)),
                        sql.SQL(",").join(sql.Placeholder() for _ in record)), tuple(record.values()))
                    created.append({"table": table, "id": str(record["id"])})
                    return record["id"]
                clients = {"qw":{"clientId":"qw","clientName":"企微端","homePath":"/dashboard"},
                           "h5":{"clientId":"h5","clientName":"应聘H5","homePath":"/"}}
                insert("zz_application", {"application_id":"hr","application_name":"智子HR招聘系统",
                    "type":0,"app_type":1,"is_sys":0,"client":Json(clients),"dir":"hr","catalog_path":"/根目录/hr"}, ["application_id"])
                business = CONFIG["hr.bootstrap"]["business"]
                business_target = database_target(business)
                insert("zz_database", {"database_id":"hr","type":"postgresql","driver":"org.postgresql.Driver",
                    "schema_name":"hr","url":business["url"],"username":business["username"],"password":business["password"],
                    "host":business_target["host"],"port":business_target["port"],"db_name":business_target["dbname"],"status":1}, ["database_id"])
                insert("zz_tenant_application", {"tenant_id":"zz","application_id":"hr","database_id":"hr",
                    "is_default":0,"catalog_path":"/根目录/hr/zz","dir":"hr/zz"}, ["tenant_id","application_id"])
                for table, key in [("zz_button","button_id"),("zz_role","role_id")]:
                    cur.execute("select column_name from information_schema.columns where table_schema=current_user and table_name=%s order by ordinal_position", (table,))
                    columns = [r[0] for r in cur.fetchall()]
                    cur.execute(sql.SQL("select {} from {} where application_id=%s").format(
                        sql.SQL(",").join(map(sql.Identifier,columns)),sql.Identifier(table)),("default",))
                    for values in cur.fetchall():
                        row = dict(zip(columns,values));row.pop("id");row["application_id"]="hr"
                        insert(table,row,["application_id",key])
                insert("zz_menu", {"application_id":"hr","client":"qw","menu_id":"system","menu_name":"系统管理",
                    "menu_tree":"system","router_name":"hrSystem","router_path":"/system","component":"Layout",
                    "menu_seq":90,"is_hidden":0,"busi_mode":0}, ["application_id","client","menu_id"])
                menus = [("dashboard","工作台","bootstrap.status")]+MENUS
                for index,(menu,label,ds) in enumerate(menus):
                    insert("zz_menu", {"application_id":"hr","client":"qw","menu_id":menu,"menu_name":label,
                        "menu_tree":menu if menu=="dashboard" else "system/"+menu,
                        "parent_menu_id":"" if menu=="dashboard" else "system",
                        "router_name":"hr_"+menu,"router_path":"/dashboard" if menu=="dashboard" else "/system/"+menu,
                        "component":"dashboard/index" if menu=="dashboard" else "platform/"+menu,
                        "menu_seq":index+1,"is_hidden":0,"busi_mode":0}, ["application_id","client","menu_id"])
                    model,dataset = ds.split(".")
                    buttons = ["search"] if menu=="dashboard" else ["search","increase","modify"]
                    for button in buttons:
                        insert("zz_menu_button",{"application_id":"hr","menu_id":menu,"button_id":button,
                            "label":{"search":"查询","increase":"新增","modify":"修改"}[button],"event":button,
                            "icon":{"search":"Search","increase":"Plus","modify":"Edit"}[button],
                            "type":"primary","seq":10 if button=="search" else 20,"open_type":0,
                            "display_position":2 if button=="modify" else 1,"no_auth":0},["application_id","menu_id","button_id"])
                        insert("zz_menu_button_op",{"application_id":"hr","d_application_id":"hr" if menu=="dashboard" else "default",
                            "menu_id":menu,"button_id":button,"model_id":model,"dataset_id":dataset},
                            ["application_id","menu_id","button_id","model_id","dataset_id"])
                insert("zz_menu", {"application_id":"hr","client":"h5","menu_id":"portal","menu_name":"招聘首页",
                    "menu_tree":"portal","router_name":"hrPortal","router_path":"/","component":"portal/index",
                    "menu_seq":1,"is_hidden":0,"busi_mode":0},["application_id","client","menu_id"])
                insert("zz_menu_button",{"application_id":"hr","menu_id":"portal","button_id":"search",
                    "label":"招聘信息","event":"search","type":"primary","seq":10,"display_position":1,"no_auth":0},
                    ["application_id","menu_id","button_id"])
                insert("zz_menu_button_op",{"application_id":"hr","d_application_id":"hr","menu_id":"portal",
                    "button_id":"search","model_id":"bootstrap","dataset_id":"portal"},
                    ["application_id","menu_id","button_id","model_id","dataset_id"])
                insert("zz_model",{"application_id":"hr","model_id":"bootstrap","model_name":"建项状态"},["application_id","model_id"])
                for ds in ["status","portal"]:
                    insert("zz_dataset",{"application_id":"hr","model_id":"bootstrap","dataset_id":ds,
                        "dataset_type":"bean","dataset_desc":"建项状态" if ds=="status" else "公开招聘入口"},
                        ["application_id","model_id","dataset_id"])
                for client,menu in [("qw","dashboard"),("h5","portal")]:
                    insert("zz_tenant_menu_button",{"tenant_id":"zz","application_id":"hr","client":client,
                        "menu_id":menu,"button_id":"search"}, ["tenant_id","application_id","client","menu_id","button_id"])
            checks={}
            for table in ["zz_application","zz_database","zz_tenant_application","zz_menu","zz_model","zz_dataset",
                          "zz_menu_button","zz_menu_button_op","zz_tenant_menu_button","zz_button","zz_role"]:
                column="database_id" if table=="zz_database" else "application_id"
                cur.execute(sql.SQL("select count(*) from {} where {}=%s").format(sql.Identifier(table),sql.Identifier(column)),("hr",))
                checks[table]=cur.fetchone()[0]
    connection.close()
    if opts.apply:
        directory=ROOT/".local";directory.mkdir(exist_ok=True)
        (directory/("migration-"+str(base)+".json")).write_text(json.dumps({"created":created,"counts":checks},indent=2))
    print(json.dumps({"mode":"apply" if opts.apply else "check","createdCount":len(created),"counts":checks},ensure_ascii=False))

if __name__ == "__main__": main()
