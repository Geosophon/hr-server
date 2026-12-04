"""Read the migration target from the operator's local PostgreSQL configuration."""

from urllib.parse import unquote, urlsplit


def database_target(config):
    url = config["url"]
    if not url.startswith("jdbc:"):
        raise ValueError("Expected a PostgreSQL JDBC URL in the local data source configuration")
    target = urlsplit(url[5:])
    if target.scheme != "postgresql" or not target.hostname or not target.path.lstrip("/"):
        raise ValueError("The local PostgreSQL data source needs a host and database name")
    return {
        "host": target.hostname,
        "port": target.port or 5432,
        "dbname": unquote(target.path.lstrip("/")),
    }
