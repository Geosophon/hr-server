"""Rename only the HR platform application; preserve a guarded rollback snapshot."""
import argparse
import json
from contextlib import closing

from tools.migrations.init_platform import CONFIG, ROOT, connect

OLD_NAME = "智能HR招聘系统"
NEW_NAME = "智子HR招聘系统"
BACKUP = ROOT / ".local/application-name-migration.json"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--apply", action="store_true")
    modes.add_argument("--rollback", action="store_true")
    args = parser.parse_args()
    expected, target = OLD_NAME, NEW_NAME
    if args.rollback:
        saved = json.loads(BACKUP.read_text())
        expected, target = saved["after"], saved["before"]
        if (target, expected) != (OLD_NAME, NEW_NAME):
            raise RuntimeError("Unexpected application-name backup")
    with closing(connect(CONFIG["anyline"]["datasource"])) as db, db:
        with db.cursor() as cur:
            cur.execute("select current_user, current_schema()")
            if cur.fetchone() != (CONFIG["anyline"]["datasource"]["username"], CONFIG["anyline"]["datasource"]["username"]):
                raise RuntimeError("Unexpected platform database identity")
            cur.execute(
                "select application_name from zz_application "
                "where application_id=%s for update", ("hr",)
            )
            rows = cur.fetchall()
            if len(rows) != 1:
                raise RuntimeError("Expected exactly one HR application")
            current = rows[0][0]
            if current not in (expected, target):
                raise RuntimeError("Application name changed; review conflict")
            changed = current != target
            if changed and (args.apply or args.rollback):
                if args.apply:
                    BACKUP.parent.mkdir(parents=True, exist_ok=True)
                    with BACKUP.open("w", encoding="utf-8") as backup:
                        BACKUP.chmod(0o600)
                        json.dump({"before": current, "after": target}, backup,
                                  ensure_ascii=False, indent=2)
                        backup.write("\n")
                cur.execute(
                    "update zz_application set application_name=%s "
                    "where application_id=%s and application_name=%s",
                    (target, "hr", current)
                )
                if cur.rowcount != 1:
                    raise RuntimeError("Application name update conflict")
            print(json.dumps({
                "mode": "rollback" if args.rollback else "apply" if args.apply else "check",
                "metadataChanges": int(changed), "applicationId": "hr",
                "targetName": target,
            }, ensure_ascii=False))


if __name__ == "__main__":
    main()
