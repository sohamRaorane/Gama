import http from 'k6/http'
import { check } from 'k6'
import { Counter, Trend } from 'k6/metrics'
import { b64decode, b64encode } from 'k6/encoding'

// Use the isolated demo accounts only. Each VU gets its own authenticated bridge.
const base = __ENV.MESHPAY_URI || 'http://host.docker.internal:8080'
const bridges = 4
const accepted = new Counter('payments_accepted')
const duration = new Trend('ingestion_ms', true)
const json = { 'Content-Type': 'application/json' }

export const options = {
  scenarios: { burst: { executor: 'per-vu-iterations', vus: bridges, iterations: 4, maxDuration: '30s' } },
  thresholds: { checks: ['rate==1'], payments_accepted: ['count==16'] },
}

export function setup() {
  const identities = []
  for (let i = 0; i < bridges; i++) {
    const bridgeId = 'load-' + crypto.randomUUID()
    const credentials = { credentialIdentifier: bridgeId, secret: crypto.randomUUID() }
    const registration = http.post(base + '/api/v1/auth/bridges/register',
      JSON.stringify({ bridgeId, ...credentials }), { headers: json })
    if (registration.status !== 201 && registration.status !== 200) {
      throw new Error('Could not register local test bridge, HTTP ' + registration.status)
    }
    const login = http.post(base + '/api/v1/auth/login', JSON.stringify(credentials), { headers: json })
    const headers = { ...json, Authorization: 'Bearer ' + login.json('accessToken') }
    const key = http.get(base + '/api/v1/packets/public-key', { headers })
    identities.push({ bridgeId, headers, publicKey: key.json('publicKey') })
  }
  return identities
}

export default async function (identities) {
  const { bridgeId, headers, publicKey } = identities[__VU - 1]
  const rsa = await crypto.subtle.importKey('spki', b64decode(publicKey),
    { name: 'RSA-OAEP', hash: 'SHA-256' }, false, ['encrypt'])
  const aes = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, true, ['encrypt'])
  const iv = crypto.getRandomValues(new Uint8Array(12))
  const timestamp = new Date().toISOString()
  const payment = JSON.stringify({ senderId: 'user-123', receiverId: 'user-456',
    amountMinor: 1, nonce: crypto.randomUUID(), signedAt: timestamp })
  // The fixture contains only ASCII characters. A unique nonce and IV are required per iteration.
  const bytes = new Uint8Array(payment.split('').map(c => c.charCodeAt(0)))
  const ciphertext = await crypto.subtle.encrypt({ name: 'AES-GCM', iv: iv.buffer }, aes, bytes.buffer)
  const wrapped = await crypto.subtle.encrypt({ name: 'RSA-OAEP' }, rsa, await crypto.subtle.exportKey('raw', aes))
  const packet = { packetId: crypto.randomUUID(), wrappedAesKey: b64encode(wrapped),
    iv: b64encode(iv.buffer), ciphertext: b64encode(ciphertext), ttl: 3, createdAt: timestamp }
  const body = { bridgeId, encryptedPayload: b64encode(JSON.stringify(packet)),
    senderId: 'user-123', recipientId: 'user-456', timestamp, type: 'PAYMENT' }
  const response = http.post(base + '/api/v1/packets', JSON.stringify(body), { headers })
  duration.add(response.timings.duration)
  if (check(response, { 'accepted by ingestion': r => r.status === 202 })) {
    accepted.add(1)
  }
}
