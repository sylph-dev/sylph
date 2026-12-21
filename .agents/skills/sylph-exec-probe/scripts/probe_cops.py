#!/usr/bin/env python3
"""Step over the next N executions of an opcode on a sylph_probe fork and summarize each window.

Talks to a running `./sylph serve <rom>` over HTTP. Every window runs on a private fork, so the live
session is never touched or tainted.

  python3 probe_cops.py --from 07_town --count 40              # COP (0x02) windows from a saved slot
  python3 probe_cops.py --opcode 22 --count 20 --show-net      # JSL windows from the live state

Per window it prints the opcode PC, the byte after the opcode (COP/BRK signature), how the handler
returned (continue = RTI with SP back at entry, yield = PLA;PLA;RTL with SP = entry + 3, budget =
still running after --max-instructions), instructions, frames and the net main-context WRAM change.
"""
import argparse
import json
import sys
import urllib.request
from collections import Counter


def make_call(url, password):
    endpoint = url.rstrip("/") + "/api/tool"

    def call(tool, **args):
        headers = {"Content-Type": "application/json"}
        if password:
            headers["X-Sylph-Password"] = password
        req = urllib.request.Request(
            endpoint, data=json.dumps({"tool": tool, "args": args}).encode(), headers=headers)
        resp = json.loads(urllib.request.urlopen(req, timeout=300).read())
        if not resp.get("ok"):
            raise RuntimeError(f"{tool} failed: {resp.get('error')}")
        return resp["result"]

    return call


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default="http://127.0.0.1:9999", help="Sylph server (default %(default)s)")
    ap.add_argument("--password", default=None, help="Server password, if --password was set on serve")
    ap.add_argument("--from", dest="src", default="live", help="'live' or a saved slot name (default live)")
    ap.add_argument("--opcode", default="02", help="Opcode byte in hex to stop before (default 02 = COP)")
    ap.add_argument("--count", type=int, default=40, help="Windows to run (default %(default)s)")
    ap.add_argument("--max-frames", type=int, default=60, help="Frames to wait for the opcode (default %(default)s)")
    ap.add_argument("--max-instructions", type=int, default=500000, help="Step-over budget per window")
    ap.add_argument("--show-net", action="store_true", help="Print the net WRAM bytes of each window")
    a = ap.parse_args()

    call = make_call(a.url, a.password)
    handle = call("sylph_probe", op="open", journal=True, **{"from": a.src})["handle"]
    kinds = Counter()
    by_sig = {}
    try:
        for i in range(a.count):
            at = call("sylph_probe", op="run", handle=handle, at_opcode=[a.opcode], max_frames=a.max_frames)
            if at["reason"] != "opcode":
                print(f"stopped: opcode {a.opcode} did not run within {a.max_frames} frames ({at['reason']})")
                break
            sig = call("sylph_probe", op="read", handle=handle, address=at["pc"], length=2)["values"][1]
            call("sylph_probe", op="journal", handle=handle, action="clear")
            ret = call("sylph_probe", op="run", handle=handle, until="step_over",
                       max_instructions=a.max_instructions)
            net = call("sylph_probe", op="journal", handle=handle, action="net")
            delta = ret["sp"] - ret["entry_sp"]
            if ret["reason"] != "returned":
                kind = "budget"
            elif delta == 0:
                kind = "continue"
            elif delta == 3:
                kind = "yield"
            else:
                kind = f"sp{delta:+d}"
            kinds[kind] += 1
            by_sig.setdefault(sig, Counter())[kind] += 1
            print(f"{i:4d} {at['pc']} sig=${sig:02X} {kind:8s} {ret.get('return') or '-':3s} "
                  f"instr={ret['instructions']:7d} frames={ret['frames_run']} net={net['count']}")
            if a.show_net:
                for row in net["net"][:32]:
                    print(f"       {row['wram']}  {row['old']:02X} -> {row['new']:02X}")
            if kind == "budget":
                break  # the fork is mid-handler now
    finally:
        call("sylph_probe", op="close", handle=handle)
    print("summary:", dict(kinds))
    for sig in sorted(by_sig):
        print(f"  ${sig:02X} {dict(by_sig[sig])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
