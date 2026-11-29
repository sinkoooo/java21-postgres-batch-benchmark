import http from 'k6/http';
import { check, sleep } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';

export const options = {
  scenarios: {
    side_by_side_burst: {
      executor: 'ramping-vus',
      startVUs: 1,
      stages: [
        { duration: '10s', target: 8 },
        { duration: '20s', target: 16 },
        { duration: '10s', target: 0 },
      ],
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{mode:optimized_batch}': ['p(95)<400'],
  },
};

function buildPayload(nodeCount) {
  const nodes = [
    { tempId: 'n0', parentTempId: null, nodeKey: 'org-0', nodeType: 'ORG', tierLevel: 0, status: 'ACTIVE', attributes: [{ key: 'tier', value: 'root' }] },
  ];
  for (let i = 1; i < nodeCount; i++) {
    nodes.push({
      tempId: `n${i}`,
      parentTempId: i <= 5 ? 'n0' : `n${((i - 1) % 5) + 1}`,
      nodeKey: `node-${i}`,
      nodeType: i <= 5 ? 'REGION' : 'CLUSTER',
      tierLevel: i <= 5 ? 1 : 2,
      status: 'ACTIVE',
      attributes: [
        { key: 'env', value: 'prod' },
        { key: 'region', value: `zone-${i % 3}` },
      ],
    });
  }
  return JSON.stringify(nodes);
}

const PAYLOAD = buildPayload(200);
const PARAMS = { headers: { 'Content-Type': 'application/json' } };

export default function () {
  const tenant = `k6-${__VU}-${__ITER}`;

  const writeRes = http.post(`${BASE_URL}/api/v1/nodes/${tenant}/batch`, PAYLOAD, {
    ...PARAMS,
    tags: { mode: 'optimized_batch' },
  });
  check(writeRes, { 'batch write 200': (r) => r.status === 200 });

  const readRes = http.get(`${BASE_URL}/api/v1/nodes/${tenant}/tree/cte`, {
    tags: { mode: 'optimized_cte' },
  });
  check(readRes, {
    'cte read 200': (r) => r.status === 200,
    'single SQL roundtrip': (r) => r.json('metrics.sqlStatementsExecuted') === 1,
  });

  sleep(0.2);
}
