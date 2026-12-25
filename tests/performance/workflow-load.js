// Load test: submits a 4-task diamond workflow (a -> b, c -> d, echo handlers) at a constant arrival rate and waits
// for each execution to finish. See docs/BENCHMARK_REPORT.md for how to run it and the recorded results.
//
//   k6 run -e RATE=20 -e DURATION=60s tests/performance/workflow-load.js
//
// Metrics:
//   http_req_duration{name:submit}  submit latency (POST /api/v1/executions, client side)
//   workflow_e2e_ms                  submit to COMPLETED, from the execution's own createdAt/updatedAt (server side)
//   workflow_completed / workflow_unfinished  executions that completed / did not finish within 30 s
import http from 'k6/http';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const RATE = Number(__ENV.RATE || 10);
const DURATION = __ENV.DURATION || '60s';
const WORKFLOW = 'bench-diamond';
const TERMINAL = ['COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT'];

// Defaults are the demo profile's dev-only accounts.
const author = headers(__ENV.AUTHOR_USER || 'author', __ENV.AUTHOR_PASSWORD || 'flowforge-author');
const operator = headers(__ENV.OPERATOR_USER || 'operator', __ENV.OPERATOR_PASSWORD || 'flowforge-operator');

const e2e = new Trend('workflow_e2e_ms', true);
const completed = new Counter('workflow_completed');
const unfinished = new Counter('workflow_unfinished');

export const options = {
  scenarios: {
    submit: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: RATE * 4,
      maxVUs: RATE * 20,
    },
  },
  thresholds: {
    'http_req_failed{name:submit}': ['rate<0.01'],
    workflow_unfinished: ['count==0'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const definition = {
    name: WORKFLOW,
    version: 1,
    tasks: [
      { key: 'a', handlerType: 'echo', dependsOn: [] },
      { key: 'b', handlerType: 'echo', dependsOn: ['a'] },
      { key: 'c', handlerType: 'echo', dependsOn: ['a'] },
      { key: 'd', handlerType: 'echo', dependsOn: ['b', 'c'] },
    ],
  };
  const res = http.post(`${BASE_URL}/api/v1/workflows`, JSON.stringify(definition), { headers: author });
  if (res.status !== 201 && res.status !== 409) {
    throw new Error(`publishing ${WORKFLOW} failed: ${res.status} ${res.body}`);
  }
}

export default function () {
  const submit = http.post(
    `${BASE_URL}/api/v1/executions`,
    JSON.stringify({ workflowName: WORKFLOW, version: 1, input: { iteration: exec.scenario.iterationInTest } }),
    {
      headers: { ...operator, 'Idempotency-Key': `k6-${Date.now()}-${exec.scenario.iterationInTest}` },
      tags: { name: 'submit' },
    },
  );
  if (!check(submit, { 'submit returned 201': (r) => r.status === 201 })) {
    return;
  }
  const id = submit.json('id');
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    // Every poll pays a bcrypt check; polling faster only adds load. e2e comes from server timestamps, not poll time.
    sleep(1);
    const res = http.get(`${BASE_URL}/api/v1/executions/${id}`, { headers: operator, tags: { name: 'poll' } });
    const status = res.json('status');
    if (TERMINAL.includes(status)) {
      if (check(status, { 'execution COMPLETED': (s) => s === 'COMPLETED' })) {
        completed.add(1);
        e2e.add(millis(res.json('updatedAt')) - millis(res.json('createdAt')));
      }
      return;
    }
  }
  unfinished.add(1);
}

function headers(user, password) {
  return {
    Authorization: `Basic ${encoding.b64encode(`${user}:${password}`)}`,
    'Content-Type': 'application/json',
  };
}

// The API returns microsecond timestamps; Date.parse is only specified for milliseconds.
function millis(timestamp) {
  return Date.parse(timestamp.replace(/(\.\d{3})\d*/, '$1'));
}
