"""Run the Part A Postman collection with Newman and print each call's output and request_id.
    python run_postman.py
Keys are read from .env.txt into a temporary Postman environment that is deleted after the run.
Newman's CLI output never shows request bodies, so the secret and access_token are not printed."""
import json
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).parent
env = dict(l.split("=", 1) for l in (HERE / ".env.txt").read_text().splitlines() if "=" in l)
env = {k.strip(): v.strip().strip('"') for k, v in env.items()}
values = {"client_id": env["PLAID_CLIENT_ID"], "secret": env["PLAID_SECRET"],
          "env_url": f"https://{env.get('PLAID_ENV', 'sandbox')}.plaid.com"}

fd, path = tempfile.mkstemp(suffix=".postman_environment.json")
with os.fdopen(fd, "w") as f:
    json.dump({"name": "plaid-run", "values": [{"key": k, "value": v, "enabled": True} for k, v in values.items()]}, f)
try:
    npx = shutil.which("npx") or "npx"
    subprocess.run([npx, "-y", "newman", "run", str(HERE / "plaid_part_a.postman_collection.json"), "-e", path,
                    "--reporters", "cli", "--color", "on"])
finally:
    os.remove(path)
