import { Fragment, useEffect, useMemo, useState } from 'react'
import {
  Activity, ArrowDownLeft, ArrowLeftRight, ArrowUpRight, Check, ChevronDown,
  CircleAlert, Clock3, Coins, Fingerprint, Landmark, Layers3, LoaderCircle,
  LockKeyhole, Menu, Radio, RefreshCw, Route, ShieldCheck, Wifi, X,
} from 'lucide-react'

const money = (minor = 0) => new Intl.NumberFormat('en-US', {
  style: 'currency', currency: 'USD', maximumFractionDigits: 2,
}).format(minor / 100)

const initialPayment = {
  senderId: 'user-123',
  recipientId: 'user-456',
  amount: '24.50',
  bridgeAvailable: true,
  scenario: 'NORMAL',
}

function App() {
  const [form, setForm] = useState(initialPayment)
  const [payment, setPayment] = useState(null)
  const [submitting, setSubmitting] = useState(false)
  const [resumingSettlement, setResumingSettlement] = useState(false)
  const [notice, setNotice] = useState('')
  const [menuOpen, setMenuOpen] = useState(false)

  useEffect(() => {
    if (!payment?.packetId || payment.status === 'NO_BRIDGE' || payment.processed && payment.notified) return undefined
    const timer = window.setInterval(async () => {
      try {
        const response = await fetch(`/api/simulations/${payment.packetId}`)
        if (!response.ok) return
        const next = await response.json()
        setPayment((current) => current?.packetId === next.packetId ? next : current)
      } catch {
        setNotice('Live updates paused. The payment is still being tracked.')
      }
    }, 1000)
    return () => window.clearInterval(timer)
  }, [payment?.packetId, payment?.processed, payment?.notified])

  const firstHopTtl = payment?.hops?.[0]?.ttl ?? '—'
  const meshHopCount = payment?.hops ? Math.max(0, payment.hops.length - 1) : '—'
  const statusLabel = payment?.status === 'NO_BRIDGE' ? 'NO BRIDGE' : payment?.status || 'READY'
  const riskLabel = payment?.risk || 'LOW'
  const formattedAmount = useMemo(() => {
    const value = Number(form.amount)
    return Number.isFinite(value) && value > 0 ? money(Math.round(value * 100)) : '$0.00'
  }, [form.amount])

  async function runPayment(event) {
    event.preventDefault()
    setNotice('')
    const amount = Number(form.amount)
    if (!form.senderId.trim() || !form.recipientId.trim() || !Number.isFinite(amount) || amount <= 0) {
      setNotice('Add both account names and a payment amount greater than zero.')
      return
    }
    setSubmitting(true)
    setPayment(null)
    try {
      const response = await fetch('/api/simulations', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          senderId: form.senderId.trim(),
          recipientId: form.recipientId.trim(),
          amountMinor: Math.round(amount * 100),
          bridgeAvailable: form.bridgeAvailable,
          scenario: form.scenario,
        }),
      })
      const body = await response.json().catch(() => ({}))
      if (!response.ok) throw new Error(body.message || 'The simulator could not reach the MeshPay gateway.')
      setPayment(body)
    } catch (error) {
      setNotice(error.message || 'Could not start the payment. Check the gateway and simulator services.')
    } finally {
      setSubmitting(false)
    }
  }

  async function resumeSettlement() {
    if (!payment?.packetId) return
    setResumingSettlement(true)
    try {
      const response = await fetch(`/api/simulations/${payment.packetId}/resume`, { method: 'POST' })
      const body = await response.json().catch(() => ({}))
      if (!response.ok) throw new Error(body.message || 'Could not resume settlement.')
      setPayment(body)
    } catch (error) {
      setNotice(error.message || 'Could not resume settlement. Try again shortly.')
    } finally {
      setResumingSettlement(false)
    }
  }

  const stages = payment?.stages || [
    { name: 'Mesh Packet Created', detail: 'Encrypt on the sender device', complete: false },
    { name: 'Ingestion Accepted', detail: 'Bridge delivers packet to MeshPay', complete: false },
    { name: 'payment.created', detail: 'Creation event published', complete: false },
    { name: 'Settlement Completed', detail: 'Apply entries to both accounts', complete: false },
    { name: 'payment.settled', detail: 'Settlement result published', complete: false },
    { name: 'Fraud Evaluated', detail: 'Check velocity and payment risk', complete: false },
    { name: 'Notification Sent', detail: 'Receipt recorded', complete: false },
  ]

  return (
    <div className="app-shell">
      <aside className={`sidebar ${menuOpen ? 'sidebar-open' : ''}`}>
        <div className="brand"><div className="brand-mark"><Layers3 size={19} strokeWidth={2.5} /></div><span>meshpay<span className="brand-period">.</span></span></div>
        <div className="workspace-switch"><div className="workspace-dot">M</div><div className="workspace-copy"><strong>MeshPay sandbox</strong><span>Personal workspace</span></div><ChevronDown size={15} /></div>
        <div className="nav-caption">WORKSPACE</div>
        <nav className="nav-list">
          <a className="nav-item active" href="#overview"><Activity size={17} /><span>Network overview</span></a>
          <a className="nav-item" href="#payments"><ArrowLeftRight size={17} /><span>Payments</span><span className="nav-count">{payment ? '1' : '0'}</span></a>
          <a className="nav-item" href="#mesh"><Route size={17} /><span>Mesh simulator</span></a>
          <a className="nav-item" href="#risk"><ShieldCheck size={17} /><span>Risk &amp; reputation</span></a>
        </nav>
        <div className="sidebar-bottom">
          <div className="connection-card"><span className="connection-indicator" /><div><strong>Local network</strong><small>Gateway connection</small></div><Wifi size={15} /></div>
          <div className="profile"><div className="avatar">AC</div><div className="profile-copy"><strong>Aditya Chavan</strong><span>Project owner</span></div><Menu size={16} /></div>
        </div>
      </aside>

      <main className="main-content" id="overview">
        <header className="topbar">
          <button className="mobile-menu icon-button" onClick={() => setMenuOpen(!menuOpen)} aria-label="Toggle navigation"><Menu size={20} /></button>
          <div className="breadcrumbs"><span>Workspace</span><span className="crumb-slash">/</span><strong>Network overview</strong></div>
          <div className="topbar-right"><div className="live-pill"><span className="live-dot" />SYSTEM LIVE</div><button className="icon-button" title="Refresh status" onClick={() => payment && fetch(`/api/simulations/${payment.packetId}`).then((r) => r.json()).then(setPayment).catch(() => {})}><RefreshCw size={16} /></button><div className="top-avatar">AC</div></div>
        </header>

        <div className="page-wrap">
          <section className="page-heading">
            <div><div className="eyebrow"><span className="eyebrow-line" />PAYMENT INFRASTRUCTURE</div><h1>Network overview</h1><p>Watch a payment travel from an offline mesh to final settlement.</p></div>
            <div className="environment-tag"><span className="environment-dot" />SANDBOX <ChevronDown size={13} /></div>
          </section>

          <section className="metrics-grid" aria-label="Current payment metrics">
            <Metric icon={<ArrowLeftRight size={17} />} label="SIMULATIONS IN SESSION" value={payment ? '1' : '0'} delta={payment ? 'Latest simulation' : 'Run a payment'} tone="mint" />
            <Metric icon={<Coins size={17} />} label="LATEST PAYMENT" value={payment ? money(payment.amountMinor) : '$0.00'} delta={payment?.processed ? payment.status.toLowerCase() : payment?.status === 'NO_BRIDGE' ? 'Not submitted' : payment?.settlementPaused ? 'Settlement paused' : 'Awaiting settlement'} tone="blue" />
            <Metric icon={<Clock3 size={17} />} label="LIFECYCLE ELAPSED" value={payment?.processed ? `${(payment.elapsedMs / 1000).toFixed(1)}s` : '—'} delta="Measured by the simulator" tone="lilac" />
            <Metric icon={<ShieldCheck size={17} />} label="BRIDGE REPUTATION" value={payment?.reputation ?? 100} delta={payment?.reputation < 100 ? 'Reduced after risk flags' : 'No risk flags recorded'} tone="amber" />
          </section>

          <section className="dashboard-grid" id="payments">
            <div className="card payment-card">
              <div className="card-heading"><div><div className="section-kicker">LIVE SIMULATION</div><h2>Send a payment</h2></div><div className="secure-label"><LockKeyhole size={13} /> ENCRYPTED</div></div>
              <form onSubmit={runPayment}>
                <label className="field-label" htmlFor="sender">FROM ACCOUNT</label>
                <div className="input-wrap"><div className="input-icon sender-icon"><ArrowUpRight size={15} /></div><input id="sender" value={form.senderId} onChange={(e) => setForm({ ...form, senderId: e.target.value })} placeholder="sender.handle" maxLength={64} /><span className="input-suffix">SENDER</span></div>
                <div className="transfer-line"><span /><div><ArrowDownLeft size={13} /></div><span /></div>
                <label className="field-label" htmlFor="recipient">TO ACCOUNT</label>
                <div className="input-wrap"><div className="input-icon receiver-icon"><ArrowDownLeft size={15} /></div><input id="recipient" value={form.recipientId} onChange={(e) => setForm({ ...form, recipientId: e.target.value })} placeholder="recipient.handle" maxLength={64} /><span className="input-suffix">RECIPIENT</span></div>
                <label className="field-label amount-label" htmlFor="amount">AMOUNT</label>
                <div className="amount-wrap"><span className="currency-symbol">$</span><input id="amount" inputMode="decimal" type="number" min="0.01" step="0.01" value={form.amount} readOnly={form.scenario === 'HIGH_AMOUNT_FRAUD'} onChange={(e) => setForm({ ...form, amount: e.target.value })} /><span className="currency-code">USD</span></div>
                <div className="amount-note"><span>{form.scenario === 'HIGH_AMOUNT_FRAUD' ? 'High amount fraud threshold' : 'Payment amount'}</span><strong>{formattedAmount}</strong></div>
                <label className="field-label bridge-label" htmlFor="bridge-availability">NEARBY BRIDGE</label>
                <select id="bridge-availability" className="scenario-select" value={form.bridgeAvailable ? 'available' : 'missing'} onChange={(event) => {
                  const bridgeAvailable = event.target.value === 'available'
                  setForm({ ...form, bridgeAvailable, scenario: bridgeAvailable ? form.scenario : 'NORMAL' })
                }}>
                  <option value="available">Bridge device in range</option>
                  <option value="missing">No bridge device found</option>
                </select>
                <label className="field-label" htmlFor="payment-scenario">PAYMENT SCENARIO</label>
                <select id="payment-scenario" className="scenario-select" disabled={!form.bridgeAvailable} value={form.scenario} onChange={(event) => {
                  const scenario = event.target.value
                  setForm({ ...form, scenario, amount: scenario === 'HIGH_AMOUNT_FRAUD' ? '1000.00' : form.amount })
                }}>
                  <option value="NORMAL">Normal settlement</option>
                  <option value="HIGH_AMOUNT_FRAUD">High amount fraud review ($1,000)</option>
                  <option value="SETTLEMENT_INTERRUPTION">Settlement interrupted after ingestion</option>
                </select>
                <p className="scenario-help">{!form.bridgeAvailable
                  ? 'The encrypted packet expires at TTL zero; it is never submitted to MeshPay.'
                  : form.scenario === 'HIGH_AMOUNT_FRAUD'
                    ? 'Submits $1,000 to trigger the high-amount fraud review. Settlement can continue.'
                    : form.scenario === 'SETTLEMENT_INTERRUPTION'
                      ? 'Ingestion accepts the payment. Resume settlement below to complete it.'
                      : 'Follow an encrypted payment through the normal service lifecycle.'}</p>
                {notice && <div className="notice"><CircleAlert size={16} /><span>{notice}</span><button type="button" aria-label="Dismiss" onClick={() => setNotice('')}><X size={14} /></button></div>}
                <button className="submit-button" disabled={submitting} type="submit">{submitting ? <><LoaderCircle className="spin" size={17} /> Starting simulation…</> : <><Radio size={17} /> Run payment simulation <span>↗</span></>}</button>
                <div className="form-footnote"><LockKeyhole size={12} />{form.bridgeAvailable ? 'Bridge credentials stay on the simulator.' : 'No bridge credentials or backend payment are created.'}</div>
              </form>
            </div>

            <div className="card lifecycle-card">
            <div className="card-heading lifecycle-heading"><div><div className="section-kicker">PAYMENT LIFECYCLE</div><h2>Live transaction</h2></div><span className={`status-chip ${payment ? payment.status.toLowerCase() : 'idle'}`}><span />{payment ? statusLabel : 'AWAITING PAYMENT'}</span></div>
              {!payment ? <div className="empty-state"><div className="empty-orbit"><ArrowLeftRight size={25} /></div><strong>Your payment will appear here</strong><span>Start a simulation to follow each service hop in real time.</span><div className="empty-mini-route"><i /><b /><i /><b /><i /></div></div> : <>
                <div className="payment-summary"><div><span>PAYMENT AMOUNT</span><strong>{money(payment.amountMinor)}</strong></div><div><span>PACKET ID</span><code>{payment.packetId}</code></div><div className="risk-summary"><span>RISK LEVEL</span><strong className={`risk-${riskLabel.toLowerCase()}`}><i />{riskLabel}</strong></div></div>
                <div className="lifecycle-track">{stages.map((stage, index) => <div className={`stage ${stage.complete ? 'stage-done' : index === stages.findIndex((item) => !item.complete) ? 'stage-current' : ''}`} key={stage.name}><div className="stage-marker">{stage.complete ? <Check size={13} /> : <span>{String(index + 1).padStart(2, '0')}</span>}</div><div className="stage-copy"><strong>{stage.name}</strong><span>{stage.detail}</span></div>{index < stages.length - 1 && <div className={`stage-connector ${stage.complete ? 'connector-done' : ''}`} />}</div>)}</div>
                {payment.error && <div className="status-note"><CircleAlert size={14} />{payment.error}</div>}
                {payment.settlementPaused && <button className="resume-button" type="button" disabled={resumingSettlement} onClick={resumeSettlement}>{resumingSettlement ? <><LoaderCircle className="spin" size={15} /> Resuming settlement…</> : 'Resume settlement'}</button>}
                <div className="trace-footer"><span><span className="trace-pulse" />{payment.status === 'NO_BRIDGE' ? 'OFFLINE TRACE' : 'LIVE TRACE'}</span><code>{payment.bridgeId || 'NO BRIDGE FOUND'}</code><button className="text-button" onClick={() => navigator.clipboard?.writeText(payment.packetId)}>Copy packet ID</button></div>
              </>}
            </div>
          </section>

          <section className="lower-grid">
            <div className="card mesh-card" id="mesh">
              <div className="card-heading"><div><div className="section-kicker">{payment?.status === 'NO_BRIDGE' ? 'OFFLINE MESH' : 'OFFLINE-TO-ONLINE'}</div><h2>Mesh route</h2></div><div className={`mesh-live ${payment?.status === 'NO_BRIDGE' ? 'mesh-missing' : ''}`}><span />{payment?.status === 'NO_BRIDGE' ? 'TTL EXPIRED' : payment ? 'ROUTE ACTIVE' : 'READY'}</div></div>
              <div className="mesh-route">
                {payment?.hops?.length ? payment.hops.map((hop, index) => {
                  const isSender = index === 0
                  const isBridge = hop.deviceId === payment.bridgeId
                  const title = isSender ? 'Sender' : isBridge ? 'Bridge' : hop.deviceId.replace(/^relay-/, 'Relay ')
                  const tone = isSender ? 'sender' : isBridge ? 'bridge' : 'relay'
                  const icon = isSender
                    ? <Fingerprint size={18} />
                    : isBridge ? <Landmark size={18} /> : <Radio size={18} />

                  return (
                    <Fragment key={hop.deviceId}>
                      <MeshNode icon={icon} title={title} subtitle={`TTL ${hop.ttl}`} tone={tone} active={payment.status !== 'NO_BRIDGE'} />
                      {index < payment.hops.length - 1 && (
                        <RouteLine active={payment.status !== 'NO_BRIDGE'} label={`TTL ${hop.ttl} → ${payment.hops[index + 1].ttl}`} />
                      )}
                    </Fragment>
                  )
                }) : <div className="empty-state">Run a payment to see its measured mesh route and TTL.</div>}
              </div>
              <div className="mesh-footer"><div className="mesh-legend"><span><i className="legend-device" />DEVICE</span><span><i className="legend-bridge" />BRIDGE</span><span><i className="legend-packet" />ENCRYPTED PACKET</span></div><div className="ttl-note"><span>PACKET TTL</span><strong>{firstHopTtl} <small>HOPS {meshHopCount}</small></strong></div></div>
            </div>

            <div className="card activity-card" id="risk">
              <div className="card-heading"><div><div className="section-kicker">EVENT STREAM</div><h2>Service activity</h2></div><span className="activity-count">{payment ? payment.stages.filter((item) => item.complete).length : 0} / 7</span></div>
              <div className="activity-list">{[
                { name: 'Ingestion service', note: payment?.stages?.[1]?.complete ? 'Packet accepted by bridge' : 'Waiting for a packet', icon: <Layers3 size={15} />, done: !!payment?.stages?.[1]?.complete },
                { name: 'Settlement service', note: payment?.processed ? `Payment ${payment.status.toLowerCase()} · ${payment.resultPublished ? 'result published' : 'publishing result'}` : payment?.settlementPaused ? 'Consumer paused · payment remains pending' : 'Waiting for ingestion', icon: <ArrowLeftRight size={15} />, done: !!payment?.processed },
                { name: 'Fraud service', note: payment?.fraudEvaluated ? `Risk assessed · ${riskLabel}` : 'Velocity checks pending', icon: <ShieldCheck size={15} />, done: !!payment?.fraudEvaluated },
                { name: 'Notification service', note: payment?.notified ? 'Receipt recorded' : 'Waiting for outcome', icon: <Activity size={15} />, done: !!payment?.notified },
              ].map((row) => <div className="activity-row" key={row.name}><div className={`activity-icon ${row.done ? 'activity-icon-done' : ''}`}>{row.icon}</div><div className="activity-copy"><strong>{row.name}</strong><span>{row.note}</span></div><span className={`activity-state ${row.done ? 'state-done' : ''}`}>{row.done ? <Check size={14} /> : <span />}</span></div>)}</div>
              <div className="activity-bottom"><span><span className="green-dot" />EVENTS STREAMING</span><span>Kafka · async</span></div>
            </div>
          </section>

          <section className="ledger-section" id="ledger">
            <div className="ledger-title"><div><div className="section-kicker">DOUBLE-ENTRY RECORD</div><h2>Settlement ledger</h2></div><span className="ledger-badge"><Landmark size={13} />{payment?.ledger?.length || 0} ENTRIES</span></div>
            <div className="card ledger-card">{payment?.ledger?.length ? <div className="ledger-table-wrap"><table><thead><tr><th>ACCOUNT</th><th>ENTRY</th><th>AMOUNT</th><th>PAYMENT</th></tr></thead><tbody>{payment.ledger.map((entry, index) => <tr key={`${entry.account_id}-${index}`}><td><span className="account-cell"><span>{index === 0 ? <ArrowUpRight size={14} /> : <ArrowDownLeft size={14} />}</span>{entry.account_id}</span></td><td><span className={`entry-type ${String(entry.entry_type).toLowerCase()}`}>{entry.entry_type}</span></td><td className="ledger-amount">{money(Number(entry.amount_minor ?? Math.round(Number(entry.amount ?? 0) * 100)))}</td><td><code>{payment.packetId.slice(0, 12)}…</code></td></tr>)}</tbody></table></div> : <div className="ledger-empty"><div className="ledger-empty-icon"><Landmark size={18} /></div><div><strong>No settlement entries yet</strong><span>Once a payment settles, debit and credit entries will show here.</span></div><span className="ledger-empty-tag">AWAITING SETTLEMENT</span></div>}</div>
          </section>
          <footer className="page-footer"><span>MESHPAY NETWORK CONSOLE <i>·</i> BUILD 0.1</span><span><span className="green-dot" />All systems operational</span></footer>
        </div>
      </main>
    </div>
  )
}

function Metric({ icon, label, value, delta, tone }) {
  return <div className="metric-card"><div className={`metric-icon ${tone}`}>{icon}</div><div className="metric-label">{label}</div><div className="metric-value">{value}</div><div className="metric-delta">{delta}</div></div>
}

function MeshNode({ icon, title, subtitle, tone, active }) {
  return <div className={`mesh-node ${active ? 'node-active' : ''}`}><div className={`node-icon ${tone}`}>{icon}</div><strong>{title}</strong><span>{subtitle}</span></div>
}

function RouteLine({ active, label }) {
  return <div className={`route-line ${active ? 'route-active' : ''}`}><span>{label}</span><div><i /><i /><i /></div></div>
}

export default App
