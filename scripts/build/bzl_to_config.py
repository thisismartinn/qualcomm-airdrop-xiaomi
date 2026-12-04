#!/usr/bin/env python3
"""Convert a Kleaf `<target>_perf_config = {...}` .bzl dict into a kernel .config fragment."""
import ast, sys
src = open(sys.argv[1]).read()
tree = ast.parse(src)
for node in tree.body:
    if isinstance(node, ast.Assign):
        d = ast.literal_eval(node.value)
        for k, v in sorted(d.items()):
            if v == "n":
                print(f"# {k} is not set")
            elif v in ("y", "m") or v.lstrip("-").isdigit() or v.startswith("0x"):
                print(f"{k}={v}")
            else:
                print(f'{k}="{v}"')
