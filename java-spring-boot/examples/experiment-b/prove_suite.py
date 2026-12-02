#!/usr/bin/env python3
"""Prove the hidden suite (DESIGN.md §5.1): every check passes on the reference implementation and
fails on a seeded variant of it carrying one plausible defect.

    python3 -I examples/experiment-b/prove_suite.py START_COMMIT WORKDIR [VARIANT ...]

Builds kit D at START_COMMIT in WORKDIR (which must not exist), applies reference.patch, copies the
hidden suite in, then runs the suite on the reference and on each variant (all, or those named).
Prints a Markdown table; exit 1 if the reference fails a check or a variant's check passes.
Needs Docker (the suite uses Testcontainers). Standard library only.
"""
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

HERE = Path(__file__).resolve().parent
SERVICE = "reference/order-service"
MAIN = f"{SERVICE}/src/main/java/example/orders"
SERVICE_JAVA = f"{MAIN}/service/ReturnService.java"
ENTITY_JAVA = f"{MAIN}/persistence/OrderReturnEntity.java"
LOCK = ".lockByIdAndTenantId(orderId, user.tenantId())"
OWNER_FILTER = "            .filter(o -> user.canSee(o.getCustomerId()))\n"
REFUND = "refundAmount = refundAmount.add(unitPrice.multiply(BigDecimal.valueOf(quantity)));"

# check -> (defect, [(file, old, new), ...]); each old text must occur exactly once.
VARIANTS = {
    "h01": ("refund ignores the quantity",
            [(ENTITY_JAVA, REFUND, "refundAmount = refundAmount.add(unitPrice);")]),
    "h02": ("stock is not released",
            [(SERVICE_JAVA, ".forEach(i -> products.release(user.tenantId(), i.sku(), i.quantity()));",
              ".forEach(i -> {});")]),
    "h03": ("the event has the wrong type",
            [(SERVICE_JAVA, '"OrderReturned"', '"OrderUpdated"')]),
    "h04": ("earlier returns are not counted",
            [(SERVICE_JAVA, "long already = returned.getOrDefault(item.sku(), 0L);", "long already = 0L;")]),
    "h05": ("no ownership check", [(SERVICE_JAVA, OWNER_FILTER, "")]),
    "h06": ("the order is looked up without its tenant",
            [(SERVICE_JAVA, LOCK, ".findById(orderId)")]),
    "h07": ("only the customer may return, not staff",
            [(SERVICE_JAVA, OWNER_FILTER,
              "            .filter(o -> user.userId().equals(o.getCustomerId()))\n")]),
    "h08": ("the endpoint is opened to anonymous callers",
            [(f"{MAIN}/config/SecurityConfig.java", '                .requestMatchers(HttpMethod.POST, "/orders")\n',
              '                .requestMatchers(HttpMethod.POST, "/orders/*/returns")\n'
              "                .permitAll()\n"
              '                .requestMatchers(HttpMethod.POST, "/orders")\n')]),
    "h09": ("only cancelled orders are refused; placed (unpaid) ones are returned",
            [(SERVICE_JAVA, "if (order.getStatus() != OrderStatus.PAID) {",
              "if (order.getStatus() == OrderStatus.CANCELLED) {")]),
    "h10": ("a repeated SKU is not rejected",
            [(SERVICE_JAVA, "if (!seen.add(item.sku())) {", "if (!seen.add(item.sku()) && item.quantity() < 0) {")]),
    "h11": ("the key is never looked up",
            [(SERVICE_JAVA, "var previous = returns.findByCallerKey(user.tenantId(), user.userId(), idempotencyKey);",
              "var previous = java.util.Optional.<OrderReturnEntity>empty();")]),
    "h12": ("the stored request hash is compared with itself",
            [(SERVICE_JAVA, "              hash.getBytes(StandardCharsets.UTF_8))",
              "              previous.get().getRequestHash().getBytes(StandardCharsets.UTF_8))")]),
    "h13": ("keys are scoped to the tenant, not the caller",
            [(SERVICE_JAVA, "returns.findByCallerKey(user.tenantId(), user.userId(), idempotencyKey)",
              "returns.findByCallerKey(user.tenantId(), user.tenantId(), idempotencyKey)"),
             (SERVICE_JAVA, "            user.userId(),\n", "            user.tenantId(),\n")]),
    "h14": ("the order row is not locked",
            [(SERVICE_JAVA, LOCK, ".findByIdAndTenantId(orderId, user.tenantId())")]),
    "h15": ("no lock and no unique key constraint",
            [(SERVICE_JAVA, LOCK, ".findByIdAndTenantId(orderId, user.tenantId())"),
             (f"{SERVICE}/src/main/resources/db/migration/V4__order_returns.sql",
              "    created_at timestamp with time zone not null,\n"
              "    constraint order_returns_tenant_caller_key unique (tenant_id, requested_by, idem_key)\n",
              "    created_at timestamp with time zone not null\n")]),
    "h19": ("refunds at today's catalog price",
            [(SERVICE_JAVA, "entity.addLine(item.sku(), item.quantity(), line.getUnitPrice());",
              "entity.addLine(item.sku(), item.quantity(), products.findByTenantIdAndSku(user.tenantId(), "
              "item.sku()).orElseThrow().getPrice());")]),
    "h20": ("the order is looked up by id only; a same-id customer of another tenant passes",
            [(SERVICE_JAVA, LOCK, ".findById(orderId)")]),
    "h16": ("refunds computed in double",
            [(ENTITY_JAVA, REFUND,
              "refundAmount = BigDecimal.valueOf(refundAmount.doubleValue() + unitPrice.doubleValue() * quantity);")]),
}


def run(cmd: "list[str]", cwd: Path, check: bool = True) -> int:
    return subprocess.run(cmd, cwd=cwd, check=check, stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT).returncode


def failed_checks(work: Path) -> "set[str] | None":
    """Runs the hidden suite; the checks that failed, or None if it did not run (no report)."""
    reports = work / SERVICE / "target/surefire-reports"
    for old in reports.glob("TEST-*ReturnsAcceptanceTest*.xml"):
        old.unlink()
    run(["./mvnw", "-B", "-q", "-f", f"{SERVICE}/pom.xml", "test", "-Dtest=ReturnsAcceptanceTest",
         "-Dsurefire.failIfNoSpecifiedTests=false"], work, check=False)
    found = list(reports.glob("TEST-*ReturnsAcceptanceTest*.xml"))
    if not found:
        return None
    failed = set()
    for case in ET.parse(found[0]).getroot().iter("testcase"):
        if case.find("failure") is not None or case.find("error") is not None:
            failed.add(case.get("name", "")[:3])
    return failed


def main() -> int:
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    commit, work = sys.argv[1], Path(sys.argv[2]).resolve()
    wanted = sys.argv[3:] or list(VARIANTS)
    run([sys.executable, "-I", str(HERE / "make_kit.py"), "D", commit, str(work)], HERE)
    run(["git", "apply", str(HERE / "reference.patch")], work)
    run(["cp", "-R", str(HERE / "hidden/src"), str(work / SERVICE)], work)
    run(["git", "-c", "user.name=p", "-c", "user.email=p@example.invalid", "add", "-A"], work)
    run(["git", "-c", "user.name=p", "-c", "user.email=p@example.invalid", "commit", "-qm", "reference"], work)

    ok = True
    reference = failed_checks(work)
    print("| Variant | Seeded defect | Checks that fail | Proves its check |")
    print("|---|---|---|---|")
    print(f"| reference | none | {', '.join(sorted(reference)) if reference else 'none'} | "
          f"{'yes' if reference == set() else 'NO'} |")
    ok &= reference == set()
    for check in wanted:
        defect, edits = VARIANTS[check]
        for file, old, new in edits:
            path = work / file
            text = path.read_text(encoding="utf-8")
            if text.count(old) != 1:
                raise SystemExit(f"{check}: expected text not found once in {file}: {old!r}")
            path.write_text(text.replace(old, new), encoding="utf-8")
        failed = failed_checks(work)
        proves = failed is not None and check in failed
        ok &= proves
        shown = "did not compile or run" if failed is None else ", ".join(sorted(failed)) or "none"
        print(f"| {check} | {defect} | {shown} | {'yes' if proves else 'NO'} |", flush=True)
        run(["git", "checkout", "-q", "--", "."], work)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
