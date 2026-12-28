import { useEffect, useMemo, useState } from 'react';
import { Client } from '@stomp/stompjs';

type RiskDecision = 'ALLOW' | 'WATCH' | 'FREEZE';

interface FeatureContribution {
  featureName: string;
  shapValue: number;
  featureValue: number;
}

interface AlertItem {
  caseId: string;
  eventId: string;
  fromToken: string;
  toToken: string;
  fromBank: string;
  toBank: string;
  amountInr: number;
  transferAmountInr: number;
  rail: string;
  decision: RiskDecision;
  tier: string;
  score: number;
  reasonCodes: string[];
  topContributors: FeatureContribution[];
  overridden: boolean;
  seedLeg: boolean;
  epochSec: number;
}

interface MetricsSnapshot {
  totalScored: number;
  totalWatch: number;
  totalFreeze: number;
  amountInterceptedInr: number;
  currentTps: number;
  p99LatencyMs: number;
  activeWindowEdges: number;
}

const REASON_TOOLTIPS: Record<string, string> = {
  SCORE_ABOVE_FREEZE_THRESHOLD: 'Risk score crossed the automatic freeze threshold (0.85+)',
  SCORE_ABOVE_WATCH_THRESHOLD: 'Risk score entered the elevated watch band (0.60–0.84)',
  SCORE_BELOW_WATCH_THRESHOLD: 'Risk score stayed within normal bounds',
  HIGH_FORWARD_RATIO: 'High share of incoming money sent right back out',
  RAPID_PASS_THROUGH: 'Quick relay: funds moved out within minutes of arrival',
  MULTI_BANK_FAN_OUT: 'Cross-bank hop spread across 3 or more banks',
  DORMANT_ACCOUNT_WAKEUP: 'Previously quiet account suddenly moved funds',
  SHORT_CYCLE_DETECTED: 'Circular loop detected back toward origin',
  ESCALATED_REPEATED_WATCH: 'Repeated suspicious hops in 30 min escalated to Freeze',
  ALLOWLISTED_PAYEE: 'Payee is allowlisted — stepped down from Freeze to Watch',
  BELOW_MIN_AUTO_FREEZE_VOLUME: 'Amount below minimum auto-freeze floor — stepped down to Watch',
  RAPID_COLLECTOR_STEP_DOWN: 'High inbound / low outbound collector profile — stepped down to Watch',
};

const formatInrExact = (n: number) =>
  new Intl.NumberFormat('en-IN', {
    style: 'currency',
    currency: 'INR',
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  }).format(Math.round(n * 100) / 100);

const normalizeSearch = (val: string) =>
  val.toLowerCase().replace(/[_-]+/g, ' ').replace(/\s+/g, ' ').trim();

export default function App() {
  const [alerts, setAlerts] = useState<AlertItem[]>([]);
  const [filter, setFilter] = useState<'ALL' | 'FREEZE' | 'WATCH'>('ALL');
  const [search, setSearch] = useState('');
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [metrics, setMetrics] = useState<MetricsSnapshot | null>(null);
  const [wsConnected, setWsConnected] = useState(false);
  const [simRunning, setSimRunning] = useState(true);
  const [attackBusy, setAttackBusy] = useState(false);
  const [copiedField, setCopiedField] = useState<string | null>(null);

  useEffect(() => {
    fetch('/api/v1/metrics')
      .then((r) => (r.ok ? r.json() : null))
      .then((data) => {
        if (data) setMetrics(data);
      })
      .catch(() => {});

    fetch('/api/cases')
      .then((r) => (r.ok ? r.json() : []))
      .then((rows: Array<Record<string, unknown>>) => {
        if (!Array.isArray(rows) || rows.length === 0) return;
        const mapped: AlertItem[] = rows.map((row) => {
          const intercepted = Number(row.amountInterceptedInr ?? 0);
          const transfer = Number(row.transferAmountInr ?? intercepted);
          return {
            caseId: String(row.caseId ?? ''),
            eventId: String(row.eventId ?? ''),
            fromToken: String(row.frozenToken ?? ''),
            toToken: '—',
            fromBank: String(row.bankId ?? ''),
            toBank: String(row.destinationBank ?? '—'),
            amountInr: intercepted,
            transferAmountInr: transfer,
            rail: String(row.rail ?? 'IMPS'),
            decision: String(row.decision ?? 'WATCH') as RiskDecision,
            tier: String(row.decision ?? 'WATCH'),
            score: Number(row.riskScore ?? 0),
            reasonCodes: safeParseArray<string>(row.reasonCodesJson),
            topContributors: safeParseArray<FeatureContribution>(row.topReasonsJson),
            overridden: false,
            seedLeg: Boolean(row.seedLeg),
            epochSec: Math.floor(Date.parse(String(row.createdAt ?? new Date().toISOString())) / 1000),
          };
        });
        setAlerts(mapped);
        if (mapped[0]) setSelectedId(mapped[0].caseId);
      })
      .catch(() => {});

    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const client = new Client({
      brokerURL: `${protocol}//${window.location.host}/ws`,
      reconnectDelay: 2500,
      onConnect: () => {
        setWsConnected(true);
        client.subscribe('/topic/alerts', (msg) => {
          const raw = JSON.parse(msg.body) as AlertItem;
          const item: AlertItem = {
            ...raw,
            transferAmountInr: raw.transferAmountInr || raw.amountInr,
            amountInr: raw.decision === 'FREEZE' ? raw.amountInr : 0,
          };
          setAlerts((prev) => {
            if (prev.some((p) => p.caseId === item.caseId)) return prev;
            return [item, ...prev].slice(0, 150);
          });
          setSelectedId((cur) => cur ?? item.caseId);
        });
        client.subscribe('/topic/metrics', (msg) => {
          setMetrics(JSON.parse(msg.body) as MetricsSnapshot);
        });
      },
      onDisconnect: () => setWsConnected(false),
    });
    client.activate();
    return () => {
      client.deactivate();
    };
  }, []);

  const kpi = useMemo(() => {
    let frozenCount = 0;
    let watchCount = 0;
    let stoppedPaise = 0;
    let watchPaise = 0;

    for (const a of alerts) {
      if (a.decision === 'FREEZE') {
        frozenCount++;
        stoppedPaise += Math.round(a.amountInr * 100);
      } else if (a.decision === 'WATCH') {
        watchCount++;
        watchPaise += Math.round((a.transferAmountInr || 0) * 100);
      }
    }
    return {
      frozenCount,
      watchCount,
      stoppedInr: stoppedPaise / 100,
      watchInr: watchPaise / 100,
    };
  }, [alerts]);

  const filteredAlerts = useMemo(() => {
    const q = normalizeSearch(search);
    return alerts.filter((a) => {
      if (filter !== 'ALL' && a.decision !== filter) return false;
      if (!q) return true;
      const haystack = normalizeSearch(`${a.caseId} ${a.fromBank} ${a.toBank} ${a.fromToken} ${a.rail}`);
      return haystack.includes(q);
    });
  }, [alerts, filter, search]);

  const selectedAlert = useMemo(
    () => filteredAlerts.find((a) => a.caseId === selectedId) ?? filteredAlerts[0] ?? null,
    [filteredAlerts, selectedId]
  );

  const contribByName = useMemo(() => {
    const map = new Map<string, FeatureContribution>();
    if (selectedAlert) {
      for (const c of selectedAlert.topContributors) {
        map.set(c.featureName, c);
      }
    }
    return map;
  }, [selectedAlert]);

  const toggleSim = async () => {
    const res = await fetch('/api/simulator/toggle', { method: 'POST' });
    if (res.ok) {
      const data = await res.json();
      setSimRunning(Boolean(data.running));
    }
  };

  const triggerSmurf = async () => {
    setAttackBusy(true);
    try {
      await fetch('/api/simulator/attack', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ type: 'SMURFING', amountInr: 500000 }),
      });
    } finally {
      setTimeout(() => setAttackBusy(false), 600);
    }
  };

  const copyValue = (key: string, val: string) => {
    navigator.clipboard?.writeText(val).catch(() => {});
    setCopiedField(key);
    setTimeout(() => setCopiedField(null), 1200);
  };

  const totalCases = kpi.frozenCount + kpi.watchCount;
  const totalMonitoredInr = Math.round((kpi.stoppedInr + kpi.watchInr) * 100) / 100;
  const freezePct =
    totalMonitoredInr > 0
      ? Math.round((kpi.stoppedInr / totalMonitoredInr) * 1000) / 10
      : totalCases > 0
      ? Math.round((kpi.frozenCount / totalCases) * 1000) / 10
      : 0;
  const watchPct = totalCases > 0 ? Math.round((100 - freezePct) * 10) / 10 : 0;

  const fwdContrib = contribByName.get('forward_ratio');
  const ptContrib = contribByName.get('pass_through_sec');
  const volContrib = contribByName.get('log_amount_to_window_median');
  const bankContrib = contribByName.get('distinct_banks');

  return (
    <div style={{ width: '100%', maxWidth: 1440, margin: '0 auto', padding: '22px 28px 36px' }}>
      {/* Editorial Hero Header */}
      <header
        className="glass-card"
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: 16,
          padding: '18px 24px',
          marginBottom: 16,
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
          <div className="live-dot" />
          <div>
            <h1
              className="display-font"
              style={{ margin: 0, fontSize: 22, fontWeight: 800, letterSpacing: '-0.02em', textTransform: 'uppercase' }}
            >
              Stop Rapid Mule-Hopping Mid-Flight
            </h1>
            <div style={{ fontSize: 13.5, color: 'var(--ink-secondary)', marginTop: 2 }}>
              {wsConnected ? 'Live Switch Stream' : 'Connecting to /ws…'} · 30-Minute Cross-Bank Hop Window · Zero-PII Tokenized
            </div>
          </div>
        </div>

        <div style={{ display: 'flex', gap: 10 }}>
          <button onClick={toggleSim} style={secondaryBtnStyle}>
            {simRunning ? 'Pause Sim' : 'Resume Sim'}
          </button>
          <button onClick={triggerSmurf} disabled={attackBusy} style={primaryBtnStyle}>
            {attackBusy ? 'Injecting…' : 'Inject ₹5L Smurf'}
          </button>
        </div>
      </header>

      {/* Top KPI Ribbon */}
      <section className="kpi-grid" style={{ marginBottom: 8 }}>
        <KpiCard
          label="MONEY STOPPED & SAVED"
          value={formatInrExact(kpi.stoppedInr)}
          sub="Blocked mid-flight before thieves could cash out."
          accent
        />
        <KpiCard
          label="FROZEN (BLOCKED)"
          value={String(kpi.frozenCount)}
          sub="Accounts halted automatically at ≥ 0.85 or repeated watch."
          tone="danger"
        />
        <KpiCard
          label="WATCHING (FLAGGED)"
          value={String(kpi.watchCount)}
          sub="Elevated 0.60–0.84 alerts held for monitoring."
          tone="warn"
        />
        <KpiCard
          label="P99 LATENCY"
          value={metrics && metrics.totalScored > 0 ? `${metrics.p99LatencyMs.toFixed(2)} ms` : '—'}
          sub={
            metrics && metrics.totalScored > 0
              ? `${metrics.totalScored.toLocaleString('en-IN')} transfers scored in real-time.`
              : 'Measured once live transfers arrive.'
          }
        />
      </section>
      <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)', marginBottom: 18, paddingLeft: 4 }}>
        Source: Live database &amp; session cases only ({totalCases} active alerts). No simulated or counterfactual loss estimates.
      </div>

      {/* Main 12-Column Row: Queue (7fr) + Visual Case Inspector (5fr) */}
      <div className="dashboard-grid" style={{ marginBottom: 18 }}>
        {/* Left: Mid-Flight Interception Queue */}
        <section className="glass-card" style={{ overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
          <div
            style={{
              display: 'flex',
              flexWrap: 'wrap',
              justifyContent: 'space-between',
              alignItems: 'center',
              gap: 10,
              padding: '15px 20px',
              borderBottom: '1px solid var(--border-hairline)',
            }}
          >
            <div className="display-font" style={{ fontWeight: 700, fontSize: 16 }}>
              Mid-Flight Interception Queue ({filteredAlerts.length})
            </div>

            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
              {(['ALL', 'FREEZE', 'WATCH'] as const).map((tier) => (
                <button
                  key={tier}
                  onClick={() => setFilter(tier)}
                  style={{
                    padding: '6px 12px',
                    borderRadius: 999,
                    border: '1px solid var(--border-hairline)',
                    background: filter === tier ? 'var(--cta-primary)' : 'var(--bg-subtle)',
                    color: filter === tier ? '#fff' : 'var(--ink-secondary)',
                    fontSize: 12.5,
                    fontWeight: 600,
                    cursor: 'pointer',
                  }}
                >
                  {tier}
                </button>
              ))}
              <input
                type="search"
                value={search}
                onChange={(e) => setSearch(e.target.value)}
                placeholder="Search bank a, case-, token…"
                style={{
                  padding: '6px 11px',
                  borderRadius: 8,
                  border: '1px solid var(--border-hairline)',
                  background: 'var(--bg-row)',
                  fontSize: 13,
                  width: 200,
                  color: 'var(--ink-primary)',
                }}
              />
            </div>
          </div>

          {filteredAlerts.length === 0 ? (
            <div style={{ padding: 48, textAlign: 'center', color: 'var(--ink-secondary)', fontSize: 14.5 }}>
              No flagged transfers match this filter. Click <strong>Inject ₹5L Smurf</strong> to watch mid-flight interception.
            </div>
          ) : (
            <div style={{ flex: 1, maxHeight: 540, overflowY: 'auto' }}>
              {filteredAlerts.map((item) => {
                const isSelected = selectedAlert?.caseId === item.caseId;
                const isFreeze = item.decision === 'FREEZE';
                const scorePct = Math.min(100, Math.max(4, item.score * 100));
                return (
                  <div
                    key={item.caseId}
                    onClick={() => setSelectedId(item.caseId)}
                    style={{
                      display: 'grid',
                      gridTemplateColumns: '98px 1fr 154px 86px',
                      alignItems: 'center',
                      gap: 12,
                      padding: '12px 18px',
                      borderBottom: '1px solid var(--border-hairline)',
                      background: isSelected ? 'var(--bg-subtle)' : 'var(--bg-row)',
                      cursor: 'pointer',
                    }}
                  >
                    <span
                      style={{
                        display: 'inline-block',
                        padding: '4px 9px',
                        borderRadius: 999,
                        fontSize: 12,
                        fontWeight: 700,
                        textAlign: 'center',
                        background: isFreeze ? 'var(--danger-bg)' : 'var(--warn-bg)',
                        color: isFreeze ? 'var(--danger-ink)' : 'var(--warn-ink)',
                      }}
                    >
                      {item.decision}
                    </span>

                    <div style={{ minWidth: 0 }}>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 7, flexWrap: 'wrap' }}>
                        <span style={{ fontSize: 14, fontWeight: 600 }}>
                          {item.fromBank} → {item.toBank}
                        </span>
                        <span
                          style={{
                            fontSize: 12,
                            fontWeight: 600,
                            padding: '1px 6px',
                            borderRadius: 5,
                            background: 'var(--bg-subtle)',
                            color: 'var(--ink-secondary)',
                          }}
                        >
                          {item.rail} · {item.seedLeg ? 'SEED' : 'HOP'}
                        </span>
                      </div>
                      <div
                        className="mono"
                        style={{
                          fontSize: 12,
                          color: 'var(--ink-secondary)',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                          marginTop: 2,
                        }}
                      >
                        {item.caseId} · {item.fromToken.slice(0, 12)}…
                      </div>
                    </div>

                    <div style={{ textAlign: 'right' }}>
                      {isFreeze ? (
                        <div className="mono" style={{ fontWeight: 700, fontSize: 13.5 }}>
                          {formatInrExact(item.amountInr)}
                        </div>
                      ) : item.transferAmountInr > 0 ? (
                        <div className="mono" style={{ fontWeight: 600, fontSize: 13, color: 'var(--ink-secondary)' }}>
                          {formatInrExact(item.transferAmountInr)} <span style={{ fontFamily: 'Inter, sans-serif' }}>(not held)</span>
                        </div>
                      ) : (
                        <div style={{ fontSize: 13, color: 'var(--ink-secondary)', fontWeight: 500 }}>
                          ₹0.00 (not held)
                        </div>
                      )}
                    </div>

                    <div style={{ textAlign: 'right' }}>
                      <div className="mono" style={{ fontSize: 13, fontWeight: 700, marginBottom: 4 }}>
                        {item.score.toFixed(3)}
                      </div>
                      <div style={{ height: 5, borderRadius: 999, background: 'var(--bg-subtle)', overflow: 'hidden' }}>
                        <div
                          style={{
                            width: `${scorePct}%`,
                            height: '100%',
                            background: isFreeze ? 'var(--danger-ink)' : 'var(--warn-ink)',
                          }}
                        />
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>

        {/* Right: Visual Case Inspector (stretched to match Queue height) */}
        <aside className="glass-card" style={{ padding: 20, display: 'flex', flexDirection: 'column', gap: 14, height: '100%' }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <div className="display-font" style={{ fontWeight: 700, fontSize: 16 }}>
              Case Inspector
            </div>
            {selectedAlert && (
              <span
                className="mono"
                style={{
                  fontSize: 12,
                  fontWeight: 700,
                  padding: '4px 10px',
                  borderRadius: 999,
                  background: selectedAlert.decision === 'FREEZE' ? 'var(--danger-bg)' : 'var(--warn-bg)',
                  color: selectedAlert.decision === 'FREEZE' ? 'var(--danger-ink)' : 'var(--warn-ink)',
                }}
              >
                {selectedAlert.decision} · RISK {selectedAlert.score.toFixed(3)}
              </span>
            )}
          </div>

          {!selectedAlert ? (
            <div style={{ fontSize: 14, color: 'var(--ink-secondary)', padding: '24px 0' }}>
              Select an alert row to inspect why MuleGuard flagged or froze it.
            </div>
          ) : (
            <>
              {/* Copy IDs bar */}
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center' }}>
                <button onClick={() => copyValue('case', selectedAlert.caseId)} style={copyChipStyle} title="Copy case ID">
                  <span className="mono">{selectedAlert.caseId}</span>
                  <span>{copiedField === 'case' ? '✓ Copied' : 'Copy'}</span>
                </button>
                <button onClick={() => copyValue('tok', selectedAlert.fromToken)} style={copyChipStyle} title="Copy tokenized account ID">
                  <span className="mono">{selectedAlert.fromToken.slice(0, 12)}…</span>
                  <span>{copiedField === 'tok' ? '✓ Copied' : 'Copy'}</span>
                </button>
                {selectedAlert.overridden && (
                  <span
                    style={{
                      fontSize: 12,
                      fontWeight: 600,
                      padding: '3px 9px',
                      borderRadius: 999,
                      background: 'var(--warn-bg)',
                      color: 'var(--warn-ink)',
                    }}
                  >
                    Policy Override
                  </span>
                )}
              </div>

              {/* Compact Flow Banner */}
              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: '1fr 1fr',
                  gap: 12,
                  padding: '12px 14px',
                  borderRadius: 10,
                  background: 'var(--bg-subtle)',
                  alignItems: 'center',
                }}
              >
                <div>
                  <div style={{ fontSize: 14, fontWeight: 700, marginBottom: 6 }}>
                    {selectedAlert.fromBank} → {selectedAlert.toBank}{' '}
                    <span style={{ fontSize: 12, fontWeight: 600, color: 'var(--ink-secondary)' }}>
                      ({selectedAlert.seedLeg ? 'SEED' : 'HOP'})
                    </span>
                  </div>
                  <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', alignItems: 'center' }}>
                    <span
                      className="mono"
                      style={{
                        fontSize: 12,
                        fontWeight: 600,
                        padding: '2px 7px',
                        borderRadius: 6,
                        background: 'var(--bg-row)',
                        border: '1px solid var(--border-hairline)',
                      }}
                    >
                      {formatInrExact(
                        selectedAlert.decision === 'FREEZE' ? selectedAlert.amountInr : selectedAlert.transferAmountInr
                      )}
                    </span>
                    <span
                      style={{
                        fontSize: 12,
                        fontWeight: 600,
                        padding: '2px 7px',
                        borderRadius: 6,
                        background: selectedAlert.decision === 'FREEZE' ? 'var(--danger-bg)' : 'var(--warn-bg)',
                        color: selectedAlert.decision === 'FREEZE' ? 'var(--danger-ink)' : 'var(--warn-ink)',
                      }}
                    >
                      {selectedAlert.decision === 'FREEZE' ? 'Frozen mid-flight' : 'Monitoring (not held)'}
                    </span>
                  </div>
                </div>
                <div style={{ fontSize: 13, lineHeight: 1.45, color: 'var(--ink-primary)' }}>
                  {buildPlainEnglishSummary(selectedAlert)}
                </div>
              </div>

              {/* 2x2 Visual Feature-Card Grid */}
              <div className="feature-grid">
                {/* 1. Forwarding Ratio */}
                <div style={featureCardStyle}>
                  <div style={microLabelStyle}>FORWARDING RATIO</div>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginTop: 6 }}>
                    <RingGauge pct={fwdContrib ? Math.min(100, Math.round(fwdContrib.featureValue * 100)) : 0} active={Boolean(fwdContrib)} />
                    <div>
                      <div className="display-font" style={{ fontSize: 17, fontWeight: 700 }}>
                        {fwdContrib ? `${Math.round(fwdContrib.featureValue * 100)}% Forwarded` : '—'}
                      </div>
                      <div style={{ fontSize: 12, color: 'var(--ink-secondary)', marginTop: 2 }}>
                        {fwdContrib ? 'Share of incoming ₹ sent back out' : 'Not in top TreeSHAP drivers'}
                      </div>
                    </div>
                  </div>
                  <ImpactPill contrib={fwdContrib} />
                </div>

                {/* 2. Pass-Through Speed */}
                <div style={featureCardStyle}>
                  <div style={microLabelStyle}>PASS-THROUGH SPEED</div>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginTop: 6 }}>
                    <ClockIcon active={Boolean(ptContrib)} />
                    <div>
                      <div className="display-font" style={{ fontSize: 17, fontWeight: 700 }}>
                        {ptContrib
                          ? ptContrib.featureValue < 0
                            ? 'No prior inflow'
                            : `${ptContrib.featureValue.toFixed(1)}s Relay`
                          : '—'}
                      </div>
                      <div style={{ fontSize: 12, color: 'var(--ink-secondary)', marginTop: 2 }}>
                        {ptContrib ? 'Time from arrival to outbound hop' : 'Not in top TreeSHAP drivers'}
                      </div>
                    </div>
                  </div>
                  <ImpactPill contrib={ptContrib} />
                </div>

                {/* 3. Transfer Volume */}
                <div style={featureCardStyle}>
                  <div style={microLabelStyle}>TRANSFER VOLUME</div>
                  <div style={{ marginTop: 6 }}>
                    <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 13, fontWeight: 600, marginBottom: 6 }}>
                      <span>vs. window median</span>
                      <span className="mono">
                        {volContrib ? `${Math.exp(volContrib.featureValue).toFixed(1)}×` : '—'}
                      </span>
                    </div>
                    <div style={{ height: 7, borderRadius: 999, background: 'var(--bg-subtle)', overflow: 'hidden' }}>
                      <div
                        style={{
                          width: volContrib ? `${Math.min(100, Math.max(10, (volContrib.featureValue / 5) * 100))}%` : '0%',
                          height: '100%',
                          background: 'var(--danger-ink)',
                        }}
                      />
                    </div>
                    <div style={{ fontSize: 12, color: 'var(--ink-secondary)', marginTop: 6 }}>
                      {volContrib ? `Log-ratio ${volContrib.featureValue.toFixed(2)} above median` : 'Not in top TreeSHAP drivers'}
                    </div>
                  </div>
                  <ImpactPill contrib={volContrib} />
                </div>

                {/* 4. Network Hop Breadth */}
                <div style={featureCardStyle}>
                  <div style={microLabelStyle}>NETWORK HOP BREADTH</div>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginTop: 6 }}>
                    <NetworkIcon active={Boolean(bankContrib)} />
                    <div>
                      <div className="display-font" style={{ fontSize: 17, fontWeight: 700 }}>
                        {bankContrib ? `${Math.round(bankContrib.featureValue)} Banks Touched` : '—'}
                      </div>
                      <div style={{ fontSize: 12, color: 'var(--ink-secondary)', marginTop: 2 }}>
                        {bankContrib ? 'Cross-bank hop spread in window' : 'Not in top TreeSHAP drivers'}
                      </div>
                    </div>
                  </div>
                  <ImpactPill contrib={bankContrib} />
                </div>
              </div>

              {/* Policy Triggered */}
              <div style={{ marginTop: 'auto', paddingTop: 4 }}>
                <div style={microLabelStyle}>POLICY TRIGGERED (HOVER FOR MEANING)</div>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 7 }}>
                  {selectedAlert.reasonCodes.map((code) => (
                    <span
                      key={code}
                      title={REASON_TOOLTIPS[code] ?? code}
                      className="mono"
                      style={{
                        fontSize: 12,
                        padding: '4px 9px',
                        borderRadius: 6,
                        background: 'var(--bg-row)',
                        border: '1px solid var(--border-hairline)',
                        cursor: 'help',
                      }}
                    >
                      {code}
                    </span>
                  ))}
                </div>
              </div>
            </>
          )}
        </aside>
      </div>

      {/* Full-Width Landscape Interception Breakdown */}
      <section className="glass-card" style={{ padding: '18px 22px' }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10, marginBottom: 12 }}>
          <div className="display-font" style={{ fontWeight: 700, fontSize: 16 }}>
            Interception Breakdown: Frozen vs. Watching Share
          </div>
          <div className="mono" style={{ fontSize: 13.5, fontWeight: 600, color: 'var(--ink-secondary)' }}>
            Total Monitored &amp; Handled: {formatInrExact(totalMonitoredInr)}
          </div>
        </div>

        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', flexWrap: 'wrap', gap: 16, marginBottom: 10 }}>
          <div>
            <div style={{ fontSize: 12, fontWeight: 700, color: 'var(--danger-ink)', letterSpacing: '0.05em' }}>
              FROZEN ({freezePct.toFixed(1)}%)
            </div>
            <div className="mono" style={{ fontSize: 26, fontWeight: 700, color: 'var(--danger-ink)', marginTop: 2 }}>
              {formatInrExact(kpi.stoppedInr)}
            </div>
            <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)' }}>
              {kpi.frozenCount} accounts blocked automatically
            </div>
          </div>

          <div style={{ textAlign: 'right' }}>
            <div style={{ fontSize: 12, fontWeight: 700, color: 'var(--warn-ink)', letterSpacing: '0.05em' }}>
              {kpi.watchInr > 0 ? `UNDER WATCH (${watchPct.toFixed(1)}%)` : 'UNDER WATCH (COUNT-ONLY)'}
            </div>
            <div className="mono" style={{ fontSize: 26, fontWeight: 700, color: 'var(--warn-ink)', marginTop: 2 }}>
              {kpi.watchInr > 0 ? formatInrExact(kpi.watchInr) : '₹0.00 (not held)'}
            </div>
            <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)' }}>
              {kpi.watchCount} elevated alerts held for monitoring
            </div>
          </div>
        </div>

        <div style={{ height: 10, borderRadius: 999, background: 'var(--warn-bg)', overflow: 'hidden', display: 'flex' }}>
          <div style={{ width: `${freezePct}%`, height: '100%', background: 'var(--danger-ink)' }} />
          <div style={{ width: `${100 - freezePct}%`, height: '100%', background: '#eab308' }} />
        </div>
      </section>
    </div>
  );
}

function ImpactPill({ contrib }: { contrib?: FeatureContribution }) {
  if (!contrib) {
    return (
      <div className="mono" style={{ fontSize: 12, color: 'var(--ink-secondary)', marginTop: 10 }}>
        —
      </div>
    );
  }
  const positive = contrib.shapValue >= 0;
  return (
    <div
      className="mono"
      style={{
        display: 'inline-block',
        marginTop: 10,
        fontSize: 12,
        fontWeight: 600,
        padding: '2px 8px',
        borderRadius: 6,
        background: positive ? 'var(--danger-bg)' : 'var(--safe-bg)',
        color: positive ? 'var(--danger-ink)' : 'var(--safe-ink)',
      }}
    >
      {positive ? '+' : ''}
      {contrib.shapValue.toFixed(2)} Impact
    </div>
  );
}

function RingGauge({ pct, active }: { pct: number; active: boolean }) {
  const r = 18;
  const c = 2 * Math.PI * r;
  const offset = c - (pct / 100) * c;
  return (
    <svg width="46" height="46" viewBox="0 0 46 46" aria-hidden="true">
      <circle cx="23" cy="23" r={r} fill="none" stroke="rgba(15,31,28,0.10)" strokeWidth="5" />
      {active && (
        <circle
          cx="23"
          cy="23"
          r={r}
          fill="none"
          stroke="var(--danger-ink)"
          strokeWidth="5"
          strokeDasharray={c}
          strokeDashoffset={offset}
          strokeLinecap="round"
          transform="rotate(-90 23 23)"
        />
      )}
    </svg>
  );
}

function ClockIcon({ active }: { active: boolean }) {
  return (
    <svg width="42" height="42" viewBox="0 0 24 24" fill="none" stroke={active ? 'var(--warn-ink)' : 'var(--ink-secondary)'} strokeWidth="2" aria-hidden="true">
      <circle cx="12" cy="13" r="8" />
      <path d="M12 9v4l2.5 2.5" strokeLinecap="round" />
      <path d="M9 2h6" strokeLinecap="round" />
    </svg>
  );
}

function NetworkIcon({ active }: { active: boolean }) {
  const stroke = active ? 'var(--danger-ink)' : 'var(--ink-secondary)';
  return (
    <svg width="42" height="42" viewBox="0 0 24 24" fill="none" stroke={stroke} strokeWidth="2" aria-hidden="true">
      <circle cx="6" cy="6" r="2.5" />
      <circle cx="18" cy="7" r="2.5" />
      <circle cx="12" cy="18" r="2.5" />
      <path d="M8.2 7.2L15.6 7M7.4 8.2L10.7 15.8M16.7 9.2L13.3 15.8" />
    </svg>
  );
}

function buildPlainEnglishSummary(alert: AlertItem): string {
  const parts: string[] = [];
  if (alert.decision === 'FREEZE') {
    parts.push(`Blocked ${formatInrExact(alert.amountInr)} moving from ${alert.fromBank} to ${alert.toBank}.`);
  } else {
    const amtNote = alert.transferAmountInr > 0 ? `${formatInrExact(alert.transferAmountInr)} ` : '';
    parts.push(`Flagged ${amtNote}transfer from ${alert.fromBank} to ${alert.toBank} (not held).`);
  }
  if (alert.reasonCodes.includes('ESCALATED_REPEATED_WATCH')) {
    parts.push('Escalated after repeated suspicious hops in 30 min.');
  } else if (alert.reasonCodes.includes('RAPID_PASS_THROUGH')) {
    parts.push('Funds forwarded shortly after arrival.');
  }
  return parts.join(' ');
}

function KpiCard({
  label,
  value,
  sub,
  accent,
  tone,
}: {
  label: string;
  value: string;
  sub: string;
  accent?: boolean;
  tone?: 'danger' | 'warn';
}) {
  const color = accent
    ? 'var(--safe-ink)'
    : tone === 'danger'
    ? 'var(--danger-ink)'
    : tone === 'warn'
    ? 'var(--warn-ink)'
    : 'var(--ink-primary)';

  return (
    <div className="glass-card" style={{ padding: '16px 18px' }}>
      <div style={microLabelStyle}>{label}</div>
      <div className="mono" style={{ fontSize: 27, fontWeight: 700, letterSpacing: '-0.02em', color, margin: '4px 0 6px' }}>
        {value}
      </div>
      <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)', lineHeight: 1.4 }}>{sub}</div>
    </div>
  );
}

function safeParseArray<T>(raw: unknown): T[] {
  if (typeof raw !== 'string') return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

const featureCardStyle: React.CSSProperties = {
  padding: '12px 14px',
  borderRadius: 10,
  background: 'var(--bg-row)',
  border: '1px solid var(--border-hairline)',
  display: 'flex',
  flexDirection: 'column',
  justifyContent: 'space-between',
};

const microLabelStyle: React.CSSProperties = {
  fontSize: 12,
  fontWeight: 700,
  letterSpacing: '0.06em',
  textTransform: 'uppercase',
  color: 'var(--ink-secondary)',
};

const copyChipStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  gap: 7,
  padding: '5px 10px',
  borderRadius: 7,
  border: '1px solid var(--border-hairline)',
  background: 'var(--bg-row)',
  fontSize: 12.5,
  color: 'var(--ink-primary)',
  cursor: 'pointer',
};

const primaryBtnStyle: React.CSSProperties = {
  padding: '9px 16px',
  borderRadius: 9,
  border: 'none',
  background: 'var(--cta-primary)',
  color: '#fff',
  fontSize: 13.5,
  fontWeight: 600,
  cursor: 'pointer',
};

const secondaryBtnStyle: React.CSSProperties = {
  padding: '9px 16px',
  borderRadius: 9,
  border: '1px solid var(--border-hairline)',
  background: 'var(--bg-row)',
  color: 'var(--ink-primary)',
  fontSize: 13.5,
  fontWeight: 600,
  cursor: 'pointer',
};
