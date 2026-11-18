#!/usr/bin/env python3
"""Проверка трёх неверных ожиданий и отключённой дедупликации на временных копиях."""

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
MVN = os.environ.get("MVN", str(ROOT / "services/mvnw"))
EVIDENCE = ROOT / "services/api-tests/target/evidence"
COMPOSE = ["docker", "compose", "-f", str(ROOT / "services/api-tests/compose.yaml")]
EVIDENCE.mkdir(parents=True, exist_ok=True)


def execute(command, log):
    with log.open("w") as output:
        return subprocess.run(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, check=False).returncode


def expect_red(project, selector, name, expected_message):
    log = EVIDENCE / f"{name}.log"
    result = execute([MVN, "-B", "-ntp", "-f", str(project / "services/pom.xml"), "-Papi-tests",
                      f"-Dtest={selector}", "-Dsurefire.failIfNoSpecifiedTests=false", "verify"], log)
    failures = []
    for report in (project / "services/api-tests/target/surefire-reports").glob("TEST-*.xml"):
        for case in ET.parse(report).findall("testcase"):
            failure = case.find("failure")
            if failure is not None:
                failures.append(failure.get("message", ""))
    if result == 0 or not any(expected_message in message for message in failures):
        raise RuntimeError(f"{name}: не подтверждено ожидаемое падение, см. {log}")
    print(f"{name}: тест упал на ожидаемой проверке", flush=True)
    return f"{name}: RED, {len(failures)} assertion failure(s)\n"


def copy_tests(destination):
    services = destination / "services"
    services.mkdir(parents=True)
    for name in ["pom.xml", "checkstyle.xml"]:
        shutil.copy2(ROOT / "services" / name, services / name)
    module = services / "api-tests"
    module.mkdir()
    shutil.copy2(ROOT / "services/api-tests/pom.xml", module / "pom.xml")
    shutil.copytree(ROOT / "services/api-tests/src", module / "src")


summary = []
with tempfile.TemporaryDirectory(prefix="api-mutations-") as temporary:
    work = Path(temporary)
    for name, source, old, new, selector, message in [
        ("wrong-health-service", "GatewayApiTest.java", 'equalTo("gateway")', 'equalTo("switch")',
         "GatewayApiTest#healthShowsAllDependencies", 'Expected: switch'),
        ("wrong-card-currency", "CardsApiTest.java", 'equalTo("643")', 'equalTo("840")',
         "CardsApiTest#createAndReadCard", 'Expected: 840'),
        ("wrong-balance", "GatewayApiTest.java", 'balance(pan, 9900)', 'balance(pan, 9901)',
         "GatewayApiTest#approvedTransactionReachesSearch", 'Expected: <9901>'),
    ]:
        project = work / name
        copy_tests(project)
        source_path = project / "services/api-tests/src/test/java/com/processing/api" / source
        text = source_path.read_text()
        if old not in text:
            raise RuntimeError(f"Не найдено ожидание {old}")
        source_path.write_text(text.replace(old, new, 1))
        summary.append(expect_red(project, selector, name, message))

    mutated = work / "dedup"
    (mutated / "services").mkdir(parents=True)
    for name in ["pom.xml", "checkstyle.xml"]:
        shutil.copy2(ROOT / "services" / name, mutated / "services" / name)
    for module in ["common", "transaction-logger"]:
        shutil.copytree(ROOT / "services" / module, mutated / "services" / module,
                        ignore=shutil.ignore_patterns("target", ".idea"))
    source_path = mutated / "services/transaction-logger/src/main/java/com/processing/transactionlogger/service/TransactionService.java"
    text = source_path.read_text()
    old = "if (existingTransaction.isPresent())"
    if old not in text:
        raise RuntimeError("Не найден блок дедупликации")
    source_path.write_text(text.replace(old, "if (false)", 1))
    if execute([MVN, "-B", "-ntp", "-f", str(mutated / "services/pom.xml"), "-Ptransaction-logger",
                "-pl", "transaction-logger", "-am", "package", "-DskipTests"], EVIDENCE / "dedup-build.log"):
        raise RuntimeError("Не собралась мутация Logger")
    if execute(["docker", "build", "-f", str(ROOT / "services/api-tests/Dockerfile"),
                "--build-arg", "SERVICE=transaction-logger", "-t", "smp-api-tests/transaction-logger:mutation",
                str(mutated)], EVIDENCE / "dedup-image.log"):
        raise RuntimeError("Не собрался контейнер мутации")
    override = work / "mutation.yaml"
    override.write_text("services:\n  transaction-logger:\n    image: smp-api-tests/transaction-logger:mutation\n")
    try:
        if execute(COMPOSE + ["-f", str(override), "up", "-d", "--no-deps", "--no-build", "--wait",
                              "--wait-timeout", "90", "transaction-logger"], EVIDENCE / "dedup-start.log"):
            raise RuntimeError("Не запустился Logger с мутацией")
        project = work / "dedup-test"
        copy_tests(project)
        summary.append(expect_red(project, "LoggerApiTest#repeatedLogReturnsExistingTransaction",
                                  "disabled-dedup", "Expected status code <200> but was <201>"))
    finally:
        if execute(COMPOSE + ["up", "-d", "--no-deps", "--no-build", "--force-recreate", "--wait",
                              "--wait-timeout", "90", "transaction-logger"], EVIDENCE / "dedup-restore.log"):
            raise RuntimeError("Не восстановился исходный Logger")

(EVIDENCE / "mutations.txt").write_text("".join(summary))
