// Checks that the in-app notices carry each vendored license and notice file whole.
// Needs the vendor/ checkouts, so it runs after scripts/sync-upstream.mjs.
import { readFile } from 'node:fs/promises';
import { requireSupportedNode } from './sync-upstream.mjs';

// An older Node has no import.meta.main, and the check below would be skipped without a word.
requireSupportedNode(process.versions.node);

const root = new URL('../', import.meta.url);
const SOURCES = [
    'vendor/slackwater/LICENSE',
    'vendor/almanac/LICENSE',
    'vendor/almanac/NOTICE',
    'vendor/slackwater-database/LICENSE',
];
// The notices file wraps and indents some texts differently from their sources.
const flatten = (text) => text.replace(/\s+/g, ' ').trim();

// Whole and in order: licenses share paragraphs, so one found alone may belong to another component.
export const holds = (notices, source) => flatten(source) !== '' && flatten(notices).includes(flatten(source));

if (import.meta.main) {
    const notices = await readFile(new URL('app/src/main/res/raw/third_party_notices.txt', root), 'utf8');
    const missing = [];
    for (const path of SOURCES) {
        if (!holds(notices, await readFile(new URL(path, root), 'utf8'))) missing.push(path);
    }
    if (missing.length) {
        console.error(`third_party_notices.txt does not hold the whole text of: ${missing.join(', ')}`);
        process.exit(1);
    }
    console.log(`Notices hold the whole text of ${SOURCES.join(', ')}.`);
}
