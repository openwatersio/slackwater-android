#!/usr/bin/env node
// Summarizes independent Macrobenchmark runs of the same journeys on one handset and proposes regression budgets
// from their run-to-run spread. See docs/validation/device-runbook.md.
//
// Usage: node scripts/benchmark-spread.mjs <benchmarkData.json>... [--metric <name>]...
// Each file is one independent run. Pass at least three.
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

// Budgets never sit closer than this to the slowest run median, so a tight spread does not flag noise.
export const MINIMUM_MARGIN = 0.1;

const median = (values) => {
    const sorted = [...values].sort((a, b) => a - b);
    const middle = Math.floor(sorted.length / 2);
    return sorted.length % 2 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
};

/** Groups each benchmark metric's samples by run. `runs` is a list of parsed benchmarkData.json files. */
export function collect(runs, metricFilter = []) {
    const series = new Map();
    runs.forEach((run, index) => {
        for (const benchmark of run.benchmarks) {
            const metrics = Object.entries(benchmark.metrics ?? {}).map(([metric, value]) => [metric, value.runs]);
            // A sampled metric such as frameOverrunMs pools every frame of a run, so each run gives one percentile.
            for (const [metric, value] of Object.entries(benchmark.sampledMetrics ?? {})) {
                for (const percentile of ['P50', 'P90', 'P95', 'P99']) {
                    if (percentile in value) metrics.push([`${metric}${percentile}`, [value[percentile]]]);
                }
            }
            for (const [metric, samples] of metrics) {
                if (metricFilter.length && !metricFilter.includes(metric)) continue;
                const key = `${benchmark.className.split('.').pop()}#${benchmark.name}\t${metric}`;
                if (!series.has(key)) series.set(key, []);
                series.get(key).push({ run: index, samples });
            }
        }
    });
    return series;
}

/**
 * The slowest run median plus the spread of run medians, and at least MINIMUM_MARGIN above that median. A later run
 * whose median exceeds the budget is a regression to investigate.
 */
export function summarize(entries) {
    const medians = entries.map((entry) => median(entry.samples));
    const samples = entries.flatMap((entry) => entry.samples);
    const slowest = Math.max(...medians);
    const spread = slowest - Math.min(...medians);
    return {
        runs: entries.length,
        medians,
        minimum: Math.min(...samples),
        median: median(samples),
        maximum: Math.max(...samples),
        spread,
        budget: slowest + Math.max(spread, slowest * MINIMUM_MARGIN),
    };
}

const format = (value) => value.toLocaleString('en-US', { minimumFractionDigits: 1, maximumFractionDigits: 1 });

export function table(series, expectedRuns) {
    const lines = [
        '| Journey | Metric | Run medians | Minimum | Median | Maximum | Spread of medians | Proposed budget |',
        '| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |',
    ];
    const notes = [];
    for (const [key, entries] of [...series].sort(([a], [b]) => a.localeCompare(b))) {
        const [journey, metric] = key.split('\t');
        const s = summarize(entries);
        if (s.runs < expectedRuns) notes.push(`${journey} ${metric} appears in ${s.runs} of ${expectedRuns} runs.`);
        lines.push(`| ${journey} | ${metric} | ${s.medians.map(format).join(' / ')} | ${format(s.minimum)} | ${format(s.median)} | ` +
            `${format(s.maximum)} | ${format(s.spread)} | ${s.runs < 3 ? 'needs 3 runs' : format(s.budget)} |`);
    }
    return [...lines, ...notes.map((note) => `\n${note}`)].join('\n');
}

function main(args) {
    const files = [];
    const metrics = [];
    for (let i = 0; i < args.length; i++) {
        if (args[i] === '--metric') metrics.push(args[++i]);
        else files.push(args[i]);
    }
    if (!files.length) {
        console.error('Usage: node scripts/benchmark-spread.mjs <benchmarkData.json>... [--metric <name>]...');
        process.exit(2);
    }
    const runs = files.map((file) => JSON.parse(readFileSync(file, 'utf8')));
    const devices = new Set(runs.map((run) => run.context?.build?.fingerprint));
    if (devices.size > 1) {
        console.error(`These runs come from different builds or devices:\n${[...devices].join('\n')}`);
        process.exit(1);
    }
    console.log(`Device: ${[...devices][0]}\nRuns: ${files.length}\n`);
    console.log(table(collect(runs, metrics), files.length));
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) main(process.argv.slice(2));
