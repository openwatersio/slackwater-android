import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { holds } from './check-notices.mjs';

const listing = JSON.parse(await readFile(new URL('../store/play-listing.json', import.meta.url), 'utf8'));

test('each listing fits Play\'s field limits', () => {
    for (const [locale, copy] of Object.entries(listing.listings)) {
        // https://support.google.com/googleplay/android-developer/answer/13393723
        assert.ok(copy.title.length <= 30, `${locale} title`);
        assert.ok(copy.shortDescription.length <= 80, `${locale} short description`);
        assert.ok(copy.fullDescription.join('\n').length <= 4000, `${locale} full description`);
    }
});

test('each description says what Premium is and how it is sold', () => {
    assert.ok(listing.listings[listing.defaultLanguage], 'the default language has a listing');
    for (const [locale, copy] of Object.entries(listing.listings)) {
        const premium = copy.fullDescription.filter((line) => /premium/i.test(line));
        assert.equal(premium.length, 1, `${locale}: ${premium.length} Premium paragraphs`);
        assert.doesNotMatch(premium[0], /not yet|nothing can be bought|unavailable/i, `${locale} says Premium cannot be bought`);
    }
    // Every build sells both products, and the yearly one renews: the listing has to say so.
    const [english] = listing.listings['en-US'].fullDescription.filter((line) => /premium/i.test(line));
    assert.match(english, /yearly subscription, which renews every year until you cancel/);
    assert.match(english, /one-time lifetime purchase/);
});

test('a vendored license counts only when the notices hold it whole, whatever the wrapping', () => {
    const license = 'Copyright (c) 2026 Another\n\nPermission is hereby granted,\nfree of charge';
    assert.ok(holds('Engine\n    Copyright (c) 2026 Another\n\n    Permission is hereby granted, free of charge\n', license));
    assert.ok(!holds('Engine\n', ' \n'));
    // Both paragraphs are present, under different components.
    assert.ok(!holds('Copyright (c) 2026 Another\n\nOther text\n\nPermission is hereby granted, free of charge', license));
});
