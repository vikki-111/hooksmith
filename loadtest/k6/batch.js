// Scenarios B, C1, C2: post an exact count of events, then exit.
//
// k6 is only the producer here. Drain time and per-attempt latency are measured from
// Postgres by measure.py, because k6 cannot see the worker.
import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const COUNT = Number(__ENV.COUNT || 120);
const VUS = Number(__ENV.VUS || 8);
const RUN_TAG = __ENV.RUN_TAG || 'lt.b.smoke';
const SUMMARY_PATH = __ENV.SUMMARY_PATH || '/out/summary.json';

export const options = {
  scenarios: {
    batch: {
      executor: 'shared-iterations',
      vus: VUS,
      iterations: COUNT,
      maxDuration: '120s',
      gracefulStop: '5s',
    },
  },
  summaryTrendStats: ['min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
};

export default function () {
  const body = JSON.stringify({
    type: RUN_TAG,
    data: { vu: __VU, iter: __ITER },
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
