// Scenario A: ingest throughput. Constant-arrival-rate POST /events for one stage.
//
// Every stage is its own k6 invocation so the summary describes exactly one offered rate.
// RUN_TAG is written as the event type, which is how measure.py scopes DB reads to this run.
import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const RATE = Number(__ENV.RATE || 100);
const DURATION = __ENV.DURATION || '30s';
const RUN_TAG = __ENV.RUN_TAG || 'lt.a.smoke';
const SUMMARY_PATH = __ENV.SUMMARY_PATH || '/out/summary.json';

export const options = {
  scenarios: {
    ingest: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      // Enough VUs to keep the schedule if a response takes ~50 ms; k6 grows up to maxVUs.
      preAllocatedVUs: Math.max(10, Math.min(100, Math.ceil(RATE / 8))),
      maxVUs: 300,
      gracefulStop: '5s',
    },
  },
  summaryTrendStats: ['min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
};

export default function () {
  const body = JSON.stringify({
    type: RUN_TAG,
    data: { vu: __VU, iter: __ITER, ts: Date.now() },
  });
  const res = http.post(`${BASE_URL}/events`, body, {
    headers: { 'Content-Type': 'application/json' },
    tags: { name: 'POST /events' },
    timeout: '30s',
  });
  check(res, { accepted: (r) => r.status === 202 });
}

export function handleSummary(data) {
  return { [SUMMARY_PATH]: JSON.stringify(data, null, 2), stdout: '' };
}
