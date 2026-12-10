#!/usr/bin/env python3
import argparse
import difflib
import pathlib
import subprocess
import sys

RESET = "select string_agg('drop table if exists ' || tablename, '; ') from pg_tables where schemaname = 'public' \\gexec\n"
SETUP = "\\set VERBOSITY sqlstate\n\\pset null '<null>'\n"


def psql(port, sql, echo):
    cmd = ["psql", "-h", "127.0.0.1", "-p", str(port), "-U", "postgres", "-d", "postgres", "-X", "-q"]
    if echo:
        cmd.append("-e")
    proc = subprocess.run(cmd, input=sql, capture_output=True, text=True, timeout=120)
    return (proc.stdout + proc.stderr).splitlines()


def run(port, sql):
    psql(port, RESET, False)
    return psql(port, SETUP + sql, True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="*")
    ap.add_argument("--pg", type=int, default=5498)
    ap.add_argument("--basalt", type=int, default=5499)
    ap.add_argument("-v", action="store_true")
    args = ap.parse_args()
    root = pathlib.Path(__file__).resolve().parent.parent / "src/test/resources/sql"
    files = [pathlib.Path(f) for f in args.files] or sorted(root.glob("*.sql"))
    failed = 0
    for f in files:
        sql = f.read_text()
        want = run(args.pg, sql)
        got = run(args.basalt, sql)
        if want == got:
            print(f"ok    {f.name}")
            continue

        failed += 1
        print(f"FAIL  {f.name}")
        diff = difflib.unified_diff(want, got, "postgres", "basalt", lineterm="", n=2)
        lines = list(diff)
        print("\n".join(lines if args.v else lines[:60]))

    print(f"\n{len(files) - failed}/{len(files)} passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
