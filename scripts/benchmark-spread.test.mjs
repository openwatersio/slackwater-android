import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { collect, summarize, table } from './benchmark-spread.mjs';

const run = (name, metric, samples) => ({
  benchmarks: [{ className: 'io.example.StationBenchmark', name, metrics: { [metric]: { runs: samples } } }],
});

test('the budget adds the spread of run medians to the slowest median', () => {
  const series = collect([
    run('coldStationList', 'launchMs', [100, 110, 120]),
    run('coldStationList', 'launchMs', [130, 140, 150]),
    run('coldStationList', 'launchMs', [105, 115, 125]),
  ]);
  const summary = summarize(series.get('StationBenchmark#coldStationList\tlaunchMs'));
  assert.deepEqual(summary.medians, [110, 140, 115]);
  assert.equal(summary.minimum, 100);
  assert.equal(summary.maximum, 150);
  assert.equal(summary.spread, 30);
  assert.equal(summary.budget, 170);
});

test('a tight spread still leaves a tenth of the slowest median', () => {
  const series = collect([run('a', 'm', [200]), run('a', 'm', [201]), run('a', 'm', [202])]);
  assert.ok(Math.abs(summarize(series.get('StationBenchmark#a\tm')).budget - 222.2) < 1e-9);
});

test('fewer than three runs give no budget, and a missing journey is named', () => {
  const series = collect([run('a', 'm', [1, 2, 3]), { benchmarks: [] }]);
  const output = table(series, 2);
  assert.match(output, /needs 3 runs/);
  assert.match(output, /StationBenchmark#a m appears in 1 of 2 runs\./);
});

test('the metric filter keeps only the named metrics', () => {
  const both = { benchmarks: [{ className: 'x.Y', name: 'z', metrics: { keep: { runs: [1] }, drop: { runs: [2] } } }] };
  assert.deepEqual([...collect([both], ['keep']).keys()], ['Y#z\tkeep']);
});

test('a sampled metric gives each run its own percentile', () => {
  const sampled = (p95) => ({ benchmarks: [{ className: 'x.LongBenchmark', name: 's', metrics: {},
    sampledMetrics: { frameOverrunMs: { P50: 1, P90: 2, P95: p95, P99: 4, runs: [[1, 2, 3]] } } }] });
  const series = collect([sampled(10), sampled(14), sampled(12)], ['frameOverrunMsP95']);
  const summary = summarize(series.get('LongBenchmark#s\tframeOverrunMsP95'));
  assert.deepEqual(summary.medians, [10, 14, 12]);
  assert.equal(summary.budget, 18);
});

test('the committed emulator map runs reproduce the medians in map-performance.md', () => {
  const load = (name) => JSON.parse(readFileSync(new URL(`../docs/validation/evidence/${name}`, import.meta.url), 'utf8'));
  const series = collect([load('map-macrobenchmark-api37.json'), load('map-macrobenchmark-api37-repeat.json')]);
  const harbour = summarize(series.get('MapBenchmark#harbourVisibleSet\tcoldVisibleStationsFirstMs'));
  assert.deepEqual(harbour.medians.map((value) => Math.round(value * 10) / 10), [969.6, 989.5]);
});
