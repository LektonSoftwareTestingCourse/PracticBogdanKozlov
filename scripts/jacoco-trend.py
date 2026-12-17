#!/usr/bin/env python3
"""Summarize branch coverage from this workflow run and the last two complete runs."""

import io
import json
import os
import subprocess
import xml.etree.ElementTree as ET
from zipfile import ZipFile


MODULES = ('gateway', 'switch', 'authorization', 'card-management')


def api(path, *args):
    return subprocess.check_output(['gh', 'api', path, *args])


def branch_coverage(archive):
    with ZipFile(io.BytesIO(archive)) as files:
        report = ET.fromstring(files.read('jacoco.xml'))
    branches = report.find("counter[@type='BRANCH']")
    covered = int(branches.attrib['covered'])
    total = covered + int(branches.attrib['missed'])
    return f'{covered}/{total} ({covered / total:.1%})' if total else '—'


def run_artifacts(repo, run_id):
    payload = json.loads(api(f'repos/{repo}/actions/runs/{run_id}/artifacts'))
    return {artifact['name']: artifact['id'] for artifact in payload['artifacts'] if not artifact['expired']}


def main():
    repo = os.environ['GITHUB_REPOSITORY']
    run_id = int(os.environ['GITHUB_RUN_ID'])
    current_number = int(os.environ['GITHUB_RUN_NUMBER'])
    branch = os.environ['GITHUB_REF_NAME']
    server = os.environ['GITHUB_SERVER_URL']
    workflow_runs = json.loads(api(f'repos/{repo}/actions/workflows/ci.yml/runs', '--method', 'GET',
                                   '-f', f'branch={branch}', '-F', 'per_page=30'))['workflow_runs']
    candidates = [(run_id, current_number)]
    candidates.extend((run['id'], run['run_number']) for run in workflow_runs
                      if run['run_number'] < current_number and run['status'] == 'completed')

    rows = []
    names = [f'jacoco-{module}' for module in MODULES]
    for candidate_id, number in candidates:
        artifacts = run_artifacts(repo, candidate_id)
        if not all(name in artifacts for name in names):
            continue
        values = [branch_coverage(api(f'repos/{repo}/actions/artifacts/{artifacts[name]}/zip')) for name in names]
        rows.append((number, candidate_id, values))
        if len(rows) == 3:
            break

    print('### JaCoCo branch coverage')
    print()
    print('| Run | Gateway | Switch | Authorization | Card Management |')
    print('| --- | ---: | ---: | ---: | ---: |')
    for number, candidate_id, values in sorted(rows):
        link = f'[{number}]({server}/{repo}/actions/runs/{candidate_id})'
        print(f"| {link} | {' | '.join(values)} |")
    if len(rows) < 3:
        print()
        print(f'{len(rows)} complete run(s) with JaCoCo XML artifacts.')


if __name__ == '__main__':
    main()
