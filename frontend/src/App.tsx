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

const FEATURE_PLAIN_LABELS: Record<string, string> = {
  forward_ratio: 'Share of incoming ₹ forwarded out',
  pass_through_sec: 'Seconds between receiving and sending',
  distinct_banks: 'Banks touched in this hop chain',
  dormancy_gap_sec: 'Time since account last sent money',
  log_amount_to_window_median: 'Amount size vs. typical live transfer',
  u_in_count: 'Recent incoming transfers to sender',
  u_out_count: 'Recent outgoing transfers from sender',
  u_unique_senders: 'Distinct people who paid sender',
  u_unique_receivers: 'Distinct receivers paid by sender',
  v_in_count: 'Recent incoming transfers to receiver',
  sender_amount_ratio: 'Amount vs. sender’s past average',
  is_cross_bank: 'Cross-bank transfer (1 = yes)',
  has_short_cycle: 'Circular money loop detected',
};

const formatInr = (n: number) =>
  new Intl.NumberFormat('en-IN', {
    style: 'currency',
    currency: 'INR',
    maximumFractionDigits: 0,
  }).format(n);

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
        const mapped: AlertItem[] = rows.map((row) => ({
          caseId: String(row.caseId ?? ''),
          eventId: String(row.eventId ?? ''),
          fromToken: String(row.frozenToken ?? ''),
          toToken: '—',
          fromBank: String(row.bankId ?? ''),
          toBank: String(row.destinationBank ?? '—'),
          amountInr: Number(row.amountInterceptedInr ?? 0),
          rail: String(row.rail ?? 'IMPS'),
          decision: String(row.decision ?? 'WATCH') as RiskDecision,
          tier: String(row.decision ?? 'WATCH'),
          score: Number(row.riskScore ?? 0),
          reasonCodes: safeParseArray<string>(row.reasonCodesJson),
          topContributors: safeParseArray<FeatureContribution>(row.topReasonsJson),
          overridden: false,
          seedLeg: Boolean(row.seedLeg),
          epochSec: Math.floor(Date.parse(String(row.createdAt ?? new Date().toISOString())) / 1000),
        }));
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
          const alert = JSON.parse(msg.body) as AlertItem;
          setAlerts((prev) => {
            if (prev.some((p) => p.caseId === alert.caseId)) return prev;
            return [alert, ...prev].slice(0, 150);
          });
          setSelectedId((cur) => cur ?? alert.caseId);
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

  // Derive KPIs & breakdown strictly from the unified alerts list so counts never drift
  const kpi = useMemo(() => {
    let frozenCount = 0;
    let watchCount = 0;
    let stoppedInr = 0;
    const byBank = new Map<string, number>();

    for (const a of alerts) {
      if (a.decision === 'FREEZE') {
        frozenCount++;
        stoppedInr += a.amountInr;
        byBank.set(a.fromBank, (byBank.get(a.fromBank) ?? 0) + a.amountInr);
      } else if (a.decision === 'WATCH') {
        watchCount++;
      }
    }
    const bankRows = Array.from(byBank.entries()).sort((a, b) => b[1] - a[1]);
    return { frozenCount, watchCount, stoppedInr, bankRows };
  }, [alerts]);

  const filteredAlerts = useMemo(() => {
    const q = search.trim().toLowerCase();
    return alerts.filter((a) => {
      if (filter !== 'ALL' && a.decision !== filter) return false;
      if (!q) return true;
      return (
        a.caseId.toLowerCase().includes(q) ||
        a.fromBank.toLowerCase().includes(q) ||
        a.toBank.toLowerCase().includes(q) ||
        a.fromToken.toLowerCase().includes(q)
      );
    });
  }, [alerts, filter, search]);

  const selectedAlert = useMemo(
    () => filteredAlerts.find((a) => a.caseId === selectedId) ?? filteredAlerts[0] ?? null,
    [filteredAlerts, selectedId]
  );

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
  const freezePct = totalCases > 0 ? Math.round((kpi.frozenCount / totalCases) * 100) : 0;

  return (
    <div style={{ width: '100%', maxWidth: 1400, margin: '0 auto', padding: '22px 24px 36px' }}>
      {/* Top Header & Action Controls */}
      <header
        className="glass-card"
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: 16,
          padding: '16px 22px',
          marginBottom: 16,
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <div className="live-dot" />
          <div>
            <h1 className="display-font" style={{ margin: 0, fontSize: 20, fontWeight: 700, letterSpacing: '-0.02em' }}>
              MuleGuard · Cyberfraud &amp; Mule-Hopping Defense
            </h1>
            <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)', marginTop: 2 }}>
              {wsConnected ? 'Live Switch Stream' : 'Connecting to /ws…'} · Active Hop Window: 30 min · Zero-PII Tokenized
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

      {/* Top KPI Ribbon (Strict Data Integrity) */}
      <section className="kpi-grid" style={{ marginBottom: 8 }}>
        <KpiCard
          label="MONEY STOPPED & SAVED"
          value={formatInr(kpi.stoppedInr)}
          sub="Blocked mid-flight before funds could move further"
          accent
        />
        <KpiCard
          label="FROZEN (BLOCKED)"
          value={String(kpi.frozenCount)}
          sub="Accounts halted automatically at ≥ 0.85 or repeated watch"
          tone="danger"
        />
        <KpiCard
          label="WATCHING (FLAGGED)"
          value={String(kpi.watchCount)}
          sub="Elevated 0.60–0.84 alerts held for monitoring"
          tone="warn"
        />
        <KpiCard
          label="P99 LATENCY"
          value={metrics && metrics.totalScored > 0 ? `${metrics.p99LatencyMs.toFixed(2)} ms` : '—'}
          sub={metrics && metrics.totalScored > 0 ? `${metrics.totalScored.toLocaleString('en-IN')} transfers scored` : 'Waiting for scored transfers'}
        />
      </section>
      <div style={{ fontSize: 11.5, color: 'var(--ink-secondary)', marginBottom: 18, paddingLeft: 4 }}>
        Source: Live database &amp; session cases only ({totalCases} active alerts). No simulated or estimated counterfactuals.
      </div>

      {/* 12-Column Workspace: Queue (7fr) + Inspector & Breakdown (5fr) */}
      <div className="dashboard-grid">
        {/* Left: Mid-Flight Interception Queue */}
        <section className="glass-card" style={{ overflow: 'hidden' }}>
          <div
            style={{
              display: 'flex',
              flexWrap: 'wrap',
              justifyContent: 'space-between',
              alignItems: 'center',
              gap: 10,
              padding: '14px 18px',
              borderBottom: '1px solid var(--border-hairline)',
            }}
          >
            <div style={{ fontWeight: 700, fontSize: 14.5 }}>
              Mid-Flight Interception Queue ({filteredAlerts.length})
            </div>

            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
              <input
                type="search"
                value={search}
                onChange={(e) => setSearch(e.target.value)}
                placeholder="Search case, bank, token…"
                style={{
                  padding: '6px 10px',
                  borderRadius: 8,
                  border: '1px solid var(--border-hairline)',
                  background: 'var(--bg-row)',
                  fontSize: 12.5,
                  width: 185,
                  color: 'var(--ink-primary)',
                }}
              />
              {(['ALL', 'FREEZE', 'WATCH'] as const).map((tier) => (
                <button
                  key={tier}
                  onClick={() => setFilter(tier)}
                  style={{
                    padding: '5px 11px',
                    borderRadius: 999,
                    border: '1px solid var(--border-hairline)',
                    background: filter === tier ? 'var(--cta-primary)' : 'var(--bg-subtle)',
                    color: filter === tier ? '#fff' : 'var(--ink-secondary)',
                    fontSize: 12,
                    fontWeight: 600,
                    cursor: 'pointer',
                  }}
                >
                  {tier}
                </button>
              ))}
            </div>
          </div>

          {filteredAlerts.length === 0 ? (
            <div style={{ padding: 36, textAlign: 'center', color: 'var(--ink-secondary)', fontSize: 13.5 }}>
              No flagged transfers match this view. Click <strong>Inject ₹5L Smurf</strong> to watch mid-flight interception.
            </div>
          ) : (
            <div style={{ maxHeight: 580, overflowY: 'auto' }}>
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
                      gridTemplateColumns: '104px 1fr 118px 92px',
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
                        fontSize: 11,
                        fontWeight: 700,
                        textAlign: 'center',
                        background: isFreeze ? 'var(--danger-bg)' : 'var(--warn-bg)',
                        color: isFreeze ? 'var(--danger-ink)' : 'var(--warn-ink)',
                      }}
                    >
                      {item.decision}
                      {item.overridden ? ' *' : ''}
                    </span>

                    <div style={{ minWidth: 0 }}>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                        <span style={{ fontSize: 13, fontWeight: 600 }}>
                          {item.fromBank} → {item.toBank}
                        </span>
                        <span
                          style={{
                            fontSize: 10.5,
                            fontWeight: 600,
                            padding: '1px 6px',
                            borderRadius: 4,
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
                          fontSize: 11,
                          color: 'var(--ink-secondary)',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                          marginTop: 2,
                        }}
                      >
                        {item.caseId} · {item.fromToken.slice(0, 14)}…
                      </div>
                    </div>

                    <div className="mono" style={{ textAlign: 'right', fontWeight: 600, fontSize: 13 }}>
                      {isFreeze ? formatInr(item.amountInr) : '—'}
                    </div>

                    <div style={{ textAlign: 'right' }}>
                      <div className="mono" style={{ fontSize: 12, fontWeight: 600, marginBottom: 4 }}>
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

        {/* Right: Case Inspector + Interception Breakdown */}
        <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
          <aside className="glass-card" style={{ padding: 20 }}>
            <div style={{ fontWeight: 700, fontSize: 14.5, marginBottom: 12 }}>
              Case Inspector
            </div>

            {!selectedAlert ? (
              <div style={{ fontSize: 13, color: 'var(--ink-secondary)' }}>
                Select an alert row to see why MuleGuard flagged or froze it.
              </div>
            ) : (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center', justifyContent: 'space-between' }}>
                  <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                    <button
                      onClick={() => copyValue('case', selectedAlert.caseId)}
                      style={copyChipStyle}
                      title="Copy case ID"
                    >
                      <span className="mono">{selectedAlert.caseId}</span>
                      <span>{copiedField === 'case' ? '✓' : 'Copy'}</span>
                    </button>
                    <button
                      onClick={() => copyValue('tok', selectedAlert.fromToken)}
                      style={copyChipStyle}
                      title="Copy tokenized account ID"
                    >
                      <span className="mono">{selectedAlert.fromToken.slice(0, 10)}…</span>
                      <span>{copiedField === 'tok' ? '✓' : 'Copy'}</span>
                    </button>
                  </div>
                  {selectedAlert.overridden && (
                    <span
                      style={{
                        fontSize: 11,
                        fontWeight: 600,
                        padding: '3px 9px',
                        borderRadius: 999,
                        background: 'var(--warn-bg)',
                        color: 'var(--warn-ink)',
                      }}
                    >
                      Policy Override: Stepped Down
                    </span>
                  )}
                </div>

                {/* Plain-English summary derived strictly from this row's real codes & values */}
                <div
                  style={{
                    padding: '10px 12px',
                    borderRadius: 10,
                    background: 'var(--bg-subtle)',
                    fontSize: 12.5,
                    lineHeight: 1.5,
                    color: 'var(--ink-primary)',
                  }}
                >
                  {buildPlainEnglishSummary(selectedAlert)}
                </div>

                <div>
                  <div style={microLabelStyle}>WHY THIS SCORE HAPPENED (TREESHAP)</div>
                  {selectedAlert.topContributors.length === 0 ? (
                    <div style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>No TreeSHAP contributors recorded</div>
                  ) : (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 9 }}>
                      {selectedAlert.topContributors.map((c) => {
                        const pct = Math.min(100, Math.max(8, (Math.abs(c.shapValue) / 7.5) * 100));
                        return (
                          <div key={c.featureName}>
                            <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 12, marginBottom: 3, gap: 8 }}>
                              <span style={{ fontWeight: 500 }}>
                                {FEATURE_PLAIN_LABELS[c.featureName] ?? c.featureName}{' '}
                                <span className="mono" style={{ fontSize: 10.5, color: 'var(--ink-secondary)' }}>
                                  ({c.featureName})
                                </span>
                              </span>
                              <span className="mono" style={{ color: 'var(--ink-secondary)', whiteSpace: 'nowrap' }}>
                                {c.shapValue >= 0 ? '+' : ''}
                                {c.shapValue.toFixed(2)}
                              </span>
                            </div>
                            <div style={{ height: 7, borderRadius: 999, background: 'var(--bg-subtle)', overflow: 'hidden' }}>
                              <div
                                style={{
                                  width: `${pct}%`,
                                  height: '100%',
                                  borderRadius: 999,
                                  background: c.shapValue >= 0 ? 'var(--danger-ink)' : 'var(--safe-ink)',
                                }}
                              />
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  )}
                </div>

                <div>
                  <div style={microLabelStyle}>POLICY REASON CODES (HOVER FOR MEANING)</div>
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                    {selectedAlert.reasonCodes.map((code) => (
                      <span
                        key={code}
                        title={REASON_TOOLTIPS[code] ?? code}
                        className="mono"
                        style={{
                          fontSize: 11,
                          padding: '3px 8px',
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
              </div>
            )}
          </aside>

          {/* Interception Breakdown (Strictly Derived from Live/DB Cases) */}
          <section className="glass-card" style={{ padding: 20 }}>
            <div style={{ fontWeight: 700, fontSize: 14.5, marginBottom: 12 }}>
              Interception Breakdown
            </div>

            <div style={{ marginBottom: 16 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 12, marginBottom: 5 }}>
                <span>Frozen vs. Watching Share</span>
                <span className="mono">
                  {totalCases > 0 ? `${freezePct}% Frozen / ${100 - freezePct}% Watch` : '—'}
                </span>
              </div>
              <div style={{ height: 8, borderRadius: 999, background: 'var(--warn-bg)', overflow: 'hidden' }}>
                <div
                  style={{
                    width: `${freezePct}%`,
                    height: '100%',
                    background: 'var(--danger-ink)',
                  }}
                />
              </div>
            </div>

            <div style={microLabelStyle}>₹ STOPPED BY ORIGIN BANK</div>
            {kpi.bankRows.length === 0 ? (
              <div style={{ fontSize: 12.5, color: 'var(--ink-secondary)' }}>
                No frozen amounts recorded yet.
              </div>
            ) : (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                {kpi.bankRows.map(([bank, amt]) => {
                  const share = kpi.stoppedInr > 0 ? (amt / kpi.stoppedInr) * 100 : 0;
                  return (
                    <div key={bank}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 12.5, marginBottom: 3 }}>
                        <span style={{ fontWeight: 600 }}>{bank}</span>
                        <span className="mono">{formatInr(amt)}</span>
                      </div>
                      <div style={{ height: 6, borderRadius: 999, background: 'var(--bg-subtle)', overflow: 'hidden' }}>
                        <div style={{ width: `${share}%`, height: '100%', background: 'var(--safe-ink)' }} />
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </section>
        </div>
      </div>
    </div>
  );
}

function buildPlainEnglishSummary(alert: AlertItem): string {
  const parts: string[] = [];
  if (alert.decision === 'FREEZE') {
    parts.push(`Blocked ${formatInr(alert.amountInr)} moving from ${alert.fromBank} to ${alert.toBank}.`);
  } else {
    parts.push(`Flagged transfer from ${alert.fromBank} to ${alert.toBank} for monitoring.`);
  }
  if (alert.reasonCodes.includes('ESCALATED_REPEATED_WATCH')) {
    parts.push('Escalated to Freeze after repeated suspicious hops within 30 minutes.');
  }
  if (alert.reasonCodes.includes('RAPID_PASS_THROUGH')) {
    parts.push('Funds were forwarded shortly after arriving.');
  }
  if (alert.reasonCodes.includes('MULTI_BANK_FAN_OUT')) {
    parts.push('Activity spread across 3 or more banks.');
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
      <div
        className="mono"
        style={{
          fontSize: 26,
          fontWeight: 700,
          letterSpacing: '-0.02em',
          color,
          margin: '4px 0 6px',
        }}
      >
        {value}
      </div>
      <div style={{ fontSize: 12, color: 'var(--ink-secondary)', lineHeight: 1.4 }}>{sub}</div>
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

const microLabelStyle: React.CSSProperties = {
  fontSize: 10.5,
  fontWeight: 700,
  letterSpacing: '0.07em',
  textTransform: 'uppercase',
  color: 'var(--ink-secondary)',
  marginBottom: 6,
};

const copyChipStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  gap: 6,
  padding: '4px 8px',
  borderRadius: 6,
  border: '1px solid var(--border-hairline)',
  background: 'var(--bg-row)',
  fontSize: 11,
  color: 'var(--ink-primary)',
  cursor: 'pointer',
};

const primaryBtnStyle: React.CSSProperties = {
  padding: '9px 15px',
  borderRadius: 9,
  border: 'none',
  background: 'var(--cta-primary)',
  color: '#fff',
  fontSize: 13,
  fontWeight: 600,
  cursor: 'pointer',
};

const secondaryBtnStyle: React.CSSProperties = {
  padding: '9px 15px',
  borderRadius: 9,
  border: '1px solid var(--border-hairline)',
  background: 'var(--bg-row)',
  color: 'var(--ink-primary)',
  fontSize: 13,
  fontWeight: 600,
  cursor: 'pointer',
};
