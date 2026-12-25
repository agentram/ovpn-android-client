#!/usr/bin/env python3
"""Check resolved Android runtime and JVM test dependencies against OSV."""

import argparse
import json
import re
import subprocess
import tempfile
import urllib.error
import urllib.request
from pathlib import Path


GRADLE_INIT = """gradle.projectsEvaluated {
    def app = gradle.rootProject.project(':app')
    app.tasks.register('xraykeeperAuditDependencies') {
        doLast {
            ['releaseRuntimeClasspath', 'debugUnitTestRuntimeClasspath'].each { name ->
                def graph = app.configurations.getByName(name).incoming.resolutionResult
                if (graph.allDependencies.any {
                    it instanceof org.gradle.api.artifacts.result.UnresolvedDependencyResult
                }) {
                    throw new GradleException("Unresolved dependencies in " + name)
                }
                graph.allComponents.each { component ->
                    def id = component.id
                    if (id instanceof org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                        println("XRAYKEEPER_MAVEN " + id.group + ":" + id.module + " " + id.version)
                    }
                }
            }
        }
    }
}
"""


def resolved_dependencies(project):
    with tempfile.TemporaryDirectory() as temporary:
        init_file = Path(temporary) / "audit.init.gradle"
        init_file.write_text(GRADLE_INIT, encoding="utf-8")
        output = subprocess.check_output(
            ["./gradlew", "--no-daemon", "--console=plain", "-q", "-I",
             str(init_file), ":app:xraykeeperAuditDependencies"],
            cwd=project,
            text=True,
        )

    coordinates = set()
    for line in output.splitlines():
        if not line.startswith("XRAYKEEPER_MAVEN "):
            continue
        match = re.fullmatch(r"XRAYKEEPER_MAVEN ([\w.-]+:[\w.-]+) ([\w.+-]+)", line)
        if match is None:
            raise SystemExit("Gradle reported an invalid dependency coordinate")
        coordinates.add(match.groups())
    if not coordinates:
        raise SystemExit("Gradle reported no dependencies to audit")
    return sorted(coordinates)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("project", type=Path, help="prepared Android Gradle project")
    args = parser.parse_args()
    coordinates = resolved_dependencies(args.project)
    queries = [
        {"package": {"ecosystem": "Maven", "name": name}, "version": version}
        for name, version in coordinates
    ]
    request = urllib.request.Request(
        "https://api.osv.dev/v1/querybatch",
        data=json.dumps({"queries": queries}).encode(),
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=45) as response:
            results = json.load(response)["results"]
    except (OSError, ValueError, KeyError) as error:
        raise SystemExit(f"Could not complete the OSV dependency audit ({type(error).__name__})")

    if len(results) != len(coordinates):
        raise SystemExit("OSV returned an incomplete dependency result")
    found = False
    for (name, version), result in zip(coordinates, results):
        ids = [advisory["id"] for advisory in result.get("vulns", [])]
        if ids:
            print(f"{name} {version}: {', '.join(ids)}")
            found = True
    if found:
        raise SystemExit("OSV found Android dependency advisories")
    print(f"OSV found no advisories in {len(coordinates)} Maven coordinates")


if __name__ == "__main__":
    main()
