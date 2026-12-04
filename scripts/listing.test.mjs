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

test('the description holds exactly one of the two Premium paragraphs', () => {
    for (const [locale, swap] of Object.entries(listing.premiumOnSale)) {
        const paragraphs = listing.listings[locale].fullDescription;
        const offSale = paragraphs.filter((line) => line.startsWith(swap.replacesParagraphStarting)).length;
        const onSale = paragraphs.filter((line) => line === swap.paragraph).length;
        assert.equal(offSale + onSale, 1, `${locale}: ${offSale} off-sale and ${onSale} on-sale paragraphs`);
    }
});

test('a vendored license counts only when the notices hold it whole, whatever the wrapping', () => {
    const license = 'Copyright (c) 2026 Another\n\nPermission is hereby granted,\nfree of charge';
    assert.ok(holds('Engine\n    Copyright (c) 2026 Another\n\n    Permission is hereby granted, free of charge\n', license));
    assert.ok(!holds('Engine\n', ' \n'));
    // Both paragraphs are present, under different components.
    assert.ok(!holds('Copyright (c) 2026 Another\n\nOther text\n\nPermission is hereby granted, free of charge', license));
});
