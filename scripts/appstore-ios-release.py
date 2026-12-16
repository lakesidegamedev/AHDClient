#!/usr/bin/env python3
"""Publish approved AHDClient 2.11.2 and submit the validated 2.11.4 build."""

import base64
import json
import os
from pathlib import Path
import runpy
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

APPLE = runpy.run_path(str(Path(__file__).resolve().parent.parent / 'apps/lakeside-ios/scripts/apple.py'))
APP_ID = '6809520914'
BUNDLE_ID = 'net.lakesidegames.ahdclient'
VERSION = '2.11.4'
BUILD_ID = '40f5862d-9b20-4644-8e6b-09c3ee146526'
APPROVED_VERSION_ID = '400b9cc2-620a-4b0c-865d-58904b97e0bd'
PUBLISHING_STATES = {'PROCESSING_FOR_APP_STORE', 'PENDING_APPLE_RELEASE', 'READY_FOR_DISTRIBUTION', 'READY_FOR_SALE'}
EDITABLE_STATES = {'PREPARE_FOR_SUBMISSION', 'READY_FOR_REVIEW', 'DEVELOPER_REJECTED', 'METADATA_REJECTED', 'REJECTED'}
SUBMITTED_STATES = {'WAITING_FOR_REVIEW', 'IN_REVIEW', 'ACCEPTED', 'PENDING_DEVELOPER_RELEASE'} | PUBLISHING_STATES
WHATS_NEW = (
    'A new title screen makes it easy to start playing, sign in, or explore the world as a guest. '
    'Briefing, Ask, and app settings are easier to navigate. On longer loads, a globe indicator '
    'shows that the game is opening and follows your device’s Reduce Motion setting.\n\n'
    'Search opens from the app navigation and shows results as you type. Action counts help you '
    'spot pending votes and other items that need your attention.'
)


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


def reference(resource, resource_id):
    return {'type': resource, 'id': resource_id}


def update(resource, resource_id, attributes):
    return request(f'{resource}/{resource_id}', method='PATCH', body={'data': {
        **reference(resource, resource_id), 'attributes': attributes}})['data']


def validate_build():
    build = request('builds/' + BUILD_ID, include='app,preReleaseVersion')
    candidate = build['data']['attributes']
    included = {item['type']: item for item in build.get('included', [])}
    train = included['preReleaseVersions']['attributes']
    if (included['apps']['id'] != APP_ID or train['platform'] != 'IOS' or train['version'] != VERSION
            or candidate['version'] != VERSION or candidate['processingState'] != 'VALID'
            or candidate['expired'] or candidate['buildAudienceType'] != 'APP_STORE_ELIGIBLE'):
        raise RuntimeError('The selected build does not match the validated iOS release')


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
        validate_build()
        previous = next(version['attributes'] for version in versions if version['id'] == APPROVED_VERSION_ID)
        if previous['appVersionState'] not in {'READY_FOR_DISTRIBUTION', 'READY_FOR_SALE'}:
            raise RuntimeError('The approved 2.11.2 version is still being published by Apple')
        inherited = {key: previous[key] for key in ('copyright', 'usesIdfa') if previous.get(key) is not None}
        version = request('appStoreVersions', method='POST', body={'data': {
            'type': 'appStoreVersions', 'attributes': {'platform': 'IOS', 'versionString': VERSION,
            'releaseType': 'AFTER_APPROVAL', **inherited}, 'relationships': {
                'app': {'data': reference('apps', APP_ID)}}}})['data']
    print('App Store draft', VERSION, version['id'], version['attributes']['appVersionState'])
    return version


def prepare_review_details(version_id):
    path = 'appStoreVersions/' + version_id + '/appStoreReviewDetail'
    current = request(path).get('data')
    previous = request('appStoreVersions/' + APPROVED_VERSION_ID + '/appStoreReviewDetail')['data']
    contact = ('contactFirstName', 'contactLastName', 'contactPhone', 'contactEmail')
    sign_in = ('demoAccountRequired', 'demoAccountName', 'demoAccountPassword')
    attributes = {key: previous['attributes'][key] for key in (*contact, *sign_in)
                  if previous['attributes'].get(key) is not None}
    if current:
        attributes.update({key: current['attributes'][key] for key in (*contact, *sign_in)
                           if current['attributes'].get(key) is not None})
    if attributes.get('demoAccountRequired'):
        password = attributes.get('demoAccountPassword') or ''
        if not password or not password.strip('*•'):
            attributes['demoAccountPassword'] = os.environ.get('ASC_DEMO_PASSWORD')
        if not all(attributes.get(key) for key in sign_in):
            raise RuntimeError('The existing App Review demo sign-in is incomplete')
    if not all(attributes.get(key) for key in contact):
        raise RuntimeError('The existing App Review contact is incomplete')
    reviewer_note = ('In 2.11.4, the signed-out title screen offers Start playing, Sign in, and Explore. '
                     'Use the review account to sign in and open Briefing, Ask, and More. '
                     'Explore is available as a guest.')
    current_notes = (current or {}).get('attributes', {}).get('notes')
    notes = current_notes or previous['attributes'].get('notes') or ''
    attributes['notes'] = notes if reviewer_note in notes else '\n\n'.join(filter(None, (notes, reviewer_note)))
    if current:
        changes = {key: value for key, value in attributes.items() if current['attributes'].get(key) != value}
        if changes:
            update('appStoreReviewDetails', current['id'], changes)
    else:
        request('appStoreReviewDetails', method='POST', body={'data': {
            'type': 'appStoreReviewDetails', 'attributes': attributes,
            'relationships': {'appStoreVersion': {'data': reference('appStoreVersions', version_id)}}}})


def submit_version():
    validate_build()
    version = prepare_version()
    version_id = version['id']
    attrs = version['attributes']
    state = attrs['appVersionState']
    version_path = 'appStoreVersions/' + version_id
    build_path = version_path + '/relationships/build'
    existing_build = request(build_path).get('data')
    if existing_build and existing_build['id'] != BUILD_ID:
        raise RuntimeError('A different build is attached to App Store version 2.11.4')
    if state in SUBMITTED_STATES and existing_build and attrs['releaseType'] == 'AFTER_APPROVAL':
        print('App Store 2.11.4 already submitted or released:', state)
        return
    if state not in EDITABLE_STATES:
        raise RuntimeError(f'App Store version 2.11.4 cannot be edited in state {state}')
    prior = request('appStoreVersions/' + APPROVED_VERSION_ID)['data']['attributes']
    changes = {key: prior[key] for key in ('copyright', 'usesIdfa')
               if attrs.get(key) is None and prior.get(key) is not None}
    if attrs.get('releaseType') != 'AFTER_APPROVAL':
        changes['releaseType'] = 'AFTER_APPROVAL'
    if changes:
        update('appStoreVersions', version_id, changes)
    if not existing_build:
        request(build_path, method='PATCH', body={'data': reference('builds', BUILD_ID)})
    locales = request(version_path + '/appStoreVersionLocalizations')['data']
    english = [locale for locale in locales if locale['attributes']['locale'] == 'en-AU']
    if len(english) != 1:
        raise RuntimeError('The existing Australian English App Store listing was not inherited')
    if english[0]['attributes'].get('whatsNew') != WHATS_NEW:
        update('appStoreVersionLocalizations', english[0]['id'], {'whatsNew': WHATS_NEW})
    prepare_review_details(version_id)
    print('Prepared 2.11.4 build, What’s New, and App Review details.')

    reviews = request('apps/' + APP_ID + '/reviewSubmissions', **{'filter[platform]': 'IOS',
        'filter[state]': 'READY_FOR_REVIEW', 'include': 'items,appStoreVersionForReview', 'limit': 20})
    items = {item['id']: item for item in reviews.get('included', []) if item['type'] == 'reviewSubmissionItems'}
    matching = []
    empty = []
    for submission in reviews['data']:
        item_refs = submission.get('relationships', {}).get('items', {}).get('data')
        if item_refs == []:
            empty.append(submission)
        if not item_refs:
            continue
        item_versions = [items[item['id']].get('relationships', {}).get('appStoreVersion', {}).get('data', {})
                         for item in item_refs if item['id'] in items]
        if any((item or {}).get('id') == version_id for item in item_versions):
            if len(item_refs) != 1:
                raise RuntimeError('The existing review draft contains additional App Store items')
            matching.append(submission)
    if len(matching) > 1:
        raise RuntimeError('Multiple review drafts match App Store version 2.11.4')
    if matching:
        submission = matching[0]
    else:
        submission = empty[0] if len(empty) == 1 else request('reviewSubmissions', method='POST', body={'data': {
            'type': 'reviewSubmissions', 'attributes': {'platform': 'IOS'},
            'relationships': {'app': {'data': reference('apps', APP_ID)}}}})['data']
        request('reviewSubmissionItems', method='POST', body={'data': {
            'type': 'reviewSubmissionItems', 'relationships': {
                'reviewSubmission': {'data': reference('reviewSubmissions', submission['id'])},
                'appStoreVersion': {'data': reference('appStoreVersions', version_id)}}}})
    submission = update('reviewSubmissions', submission['id'], {'submitted': True})
    print('Apple accepted App Review submission for 2.11.4:', submission['id'], submission['attributes']['state'])
    for _ in range(5):
        state = request(version_path)['data']['attributes']['appVersionState']
        if state in SUBMITTED_STATES:
            print('App Store 2.11.4 state:', state, 'Automatic release after approval.')
            return
        time.sleep(3)
    raise RuntimeError(f'App Store has not yet confirmed review status for 2.11.4: {state}')


def publish_approved():
    versions = [version for version in ios_versions() if version['id'] == APPROVED_VERSION_ID]
    if len(versions) != 1 or versions[0]['attributes']['versionString'] != '2.11.2':
        raise RuntimeError('The approved iOS 2.11.2 listing was not found')
    attrs = versions[0]['attributes']
    state = attrs['appVersionState']
    if state in PUBLISHING_STATES:
        print('App Store 2.11.2 already released for distribution:', state)
        return
    if state != 'PENDING_DEVELOPER_RELEASE' or attrs['releaseType'] != 'MANUAL':
        raise RuntimeError(f'iOS 2.11.2 is not approved for manual publication: {state}')
    build = request('appStoreVersions/' + APPROVED_VERSION_ID + '/build')['data']
    if (not build or build['attributes']['version'] != '2.11.2'
            or build['attributes']['processingState'] != 'VALID'):
        raise RuntimeError('The build attached to the approved version is not the validated 2.11.2 build')
    release = request('appStoreVersionReleaseRequests', method='POST', body={'data': {
        'type': 'appStoreVersionReleaseRequests', 'relationships': {
            'appStoreVersion': {'data': {'type': 'appStoreVersions', 'id': APPROVED_VERSION_ID}}}}})['data']
    print('Apple accepted publication of App Store 2.11.2:', release['id'])
    state = request('appStoreVersions/' + APPROVED_VERSION_ID)['data']['attributes']['appVersionState']
    print('App Store 2.11.2 state:', state)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(prefix='ahd-app-store-') as directory:
        key = Path(directory) / 'apple.p8'
        raw_key = os.environ['ASC_PRIVATE_KEY'].strip()
        key.write_bytes(raw_key.encode() if raw_key.startswith('-----BEGIN PRIVATE KEY-----')
                        else base64.b64decode(''.join(raw_key.split()), validate=True))
        key.chmod(0o600)
        os.environ['APPLE_API_KEY_PATH'] = str(key)
        validate_app()
        action = os.environ.get('ASC_ACTION') or 'inspect'
        {'inspect': inspect, 'prepare': prepare_version, 'publish-2.11.2': publish_approved,
         'submit-2.11.4': submit_version}[action]()
