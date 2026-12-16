#!/usr/bin/env python3
"""Inspect the AHDClient iOS release without logging private App Review data."""

import base64
import json
import os
from pathlib import Path
import runpy
import tempfile
import urllib.error
import urllib.parse
import urllib.request

APPLE = runpy.run_path(str(Path(__file__).resolve().parent.parent / 'apps/lakeside-ios/scripts/apple.py'))
APP_ID = '6809520914'
BUNDLE_ID = 'net.lakesidegames.ahdclient'
VERSION = '2.11.4'
BUILD_ID = '40f5862d-9b20-4644-8e6b-09c3ee146526'


def request(path, method='GET', body=None, **query):
    url = 'https://api.appstoreconnect.apple.com/v1/' + path
    if query:
        url += '?' + urllib.parse.urlencode(query)
    req = urllib.request.Request(url, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={'Authorization': 'Bearer ' + APPLE['token'](), 'Content-Type': 'application/json'})
    try:
        with urllib.request.urlopen(req, timeout=40) as response:
            raw = response.read()
            return json.loads(raw) if raw else {}
    except urllib.error.HTTPError as error:
        try:
            errors = json.loads(error.read()).get('errors', [])
        except ValueError:
            errors = []
        codes = [item.get('code', 'UNKNOWN') for item in errors]
        fields = [item['source']['pointer'] for item in errors if 'pointer' in item.get('source', {})]
        raise RuntimeError(f'Apple {method} {path}: HTTP {error.code}, {codes}, fields {fields}') from None


def validate_app():
    app = request('apps/' + APP_ID)['data']
    if app['attributes']['bundleId'] != BUNDLE_ID:
        raise RuntimeError('Unexpected App Store app record')


def ios_versions():
    return request('apps/' + APP_ID + '/appStoreVersions', **{
        'filter[platform]': 'IOS', 'limit': 20})['data']


def inspect():
    versions = ios_versions()
    for version in versions:
        attrs = version['attributes']
        print('iOS version', attrs['versionString'], attrs.get('appVersionState'),
              attrs.get('appStoreState'), attrs.get('releaseType'), version['id'])

    uploads = request('builds', **{'filter[app]': APP_ID, 'filter[version]': VERSION,
                                   'include': 'preReleaseVersion'})
    trains = {item['id']: item['attributes'] for item in uploads.get('included', [])
              if item['type'] == 'preReleaseVersions'}
    for build in uploads['data']:
        attrs = build['attributes']
        train = trains.get(build['relationships']['preReleaseVersion']['data']['id'], {})
        print('Candidate', train.get('platform'), train.get('version'), attrs['version'],
              attrs['processingState'], attrs.get('buildAudienceType'), attrs.get('expired'), build['id'])

    pending = [version for version in versions
               if version['attributes']['appVersionState'] == 'PENDING_DEVELOPER_RELEASE']
    for version in pending:
        version_path = 'appStoreVersions/' + version['id']
        locales = request(version_path + '/appStoreVersionLocalizations')['data']
        review = request(version_path + '/appStoreReviewDetail')['data'] or {}
        print('Approved version listing locales:', [item['attributes']['locale'] for item in locales])
        print('Approved version has a review demo sign-in:',
              bool(review.get('attributes', {}).get('demoAccountName')))
    reviews = request('apps/' + APP_ID + '/reviewSubmissions', **{'filter[platform]': 'IOS', 'limit': 10})['data']
    for review in reviews:
        print('iOS review submission', review['id'], review['attributes']['state'])


def prepare_version():
    versions = ios_versions()
    existing = [version for version in versions if version['attributes']['versionString'] == VERSION]
    if existing:
        version = existing[0]
    else:
        build = request('builds/' + BUILD_ID, include='app,preReleaseVersion')
        candidate = build['data']['attributes']
        included = {item['type']: item for item in build.get('included', [])}
        train = included['preReleaseVersions']['attributes']
        if (included['apps']['id'] != APP_ID or train['platform'] != 'IOS' or train['version'] != VERSION
                or candidate['version'] != VERSION or candidate['processingState'] != 'VALID'
                or candidate['expired'] or candidate['buildAudienceType'] != 'APP_STORE_ELIGIBLE'):
            raise RuntimeError('The selected build does not match the validated iOS release')
        version = request('appStoreVersions', method='POST', body={'data': {
            'type': 'appStoreVersions', 'attributes': {'platform': 'IOS', 'versionString': VERSION,
            'releaseType': 'AFTER_APPROVAL'}, 'relationships': {
                'app': {'data': {'type': 'apps', 'id': APP_ID}}}}})['data']
    print('App Store draft', VERSION, version['id'], version['attributes']['appVersionState'])


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(prefix='ahd-app-store-') as directory:
        key = Path(directory) / 'apple.p8'
        raw_key = os.environ['ASC_PRIVATE_KEY'].strip()
        key.write_bytes(raw_key.encode() if raw_key.startswith('-----BEGIN PRIVATE KEY-----')
                        else base64.b64decode(''.join(raw_key.split()), validate=True))
        key.chmod(0o600)
        os.environ['APPLE_API_KEY_PATH'] = str(key)
        validate_app()
        if os.environ.get('ASC_ACTION') == 'prepare':
            prepare_version()
        else:
            inspect()
