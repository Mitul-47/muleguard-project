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
  epochSec: number;
}

interface MetricsSnapshot {
  totalScored: number;
  totalWatch: number;
  totalFreeze: number;
  amountInterceptedInr: number;
  amountLostSingleBankInr: number;
  currentTps: number;
  p99LatencyMs: number;
  activeWindowEdges: number;
}

const formatInr = (n: number) =>
  new Intl.NumberFormat('en-IN', {
    style: 'currency',
    currency: 'INR',
    maximumFractionDigits: 0,
  }).format(n);

export default function App() {
  const [alerts, setAlerts] = useState<AlertItem[]>([]);
  const [filter, setFilter] = useState<'ALL' | 'FREEZE' | 'WATCH'>('ALL');
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [metrics, setMetrics] = useState<MetricsSnapshot | null>(null);
  const [wsConnected, setWsConnected] = useState(false);
  const [simRunning, setSimRunning] = useState(true);
  const [attackBusy, setAttackBusy] = useState(false);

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
          toBank: '—',
          amountInr: Number(row.amountInterceptedInr ?? 0),
          rail: 'IMPS',
          decision: (String(row.decision ?? 'WATCH') as RiskDecision),
          tier: String(row.decision ?? 'WATCH'),
          score: Number(row.riskScore ?? 0),
          reasonCodes: safeParseArray<string>(row.reasonCodesJson),
          topContributors: safeParseArray<FeatureContribution>(row.topReasonsJson),
          overridden: false,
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
          setAlerts((prev) => [alert, ...prev].slice(0, 150));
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

  const filteredAlerts = useMemo(() => {
    if (filter === 'ALL') return alerts;
    return alerts.filter((a) => a.decision === filter);
  }, [alerts, filter]);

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

  return (
    <div style={{ maxWidth: 1280, margin: '0 auto', padding: '24px 20px' }}>
      {/* Top Focal Status & Metrics Bar */}
      <header
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: 16,
          background: 'var(--bg-panel)',
          border: '1px solid var(--border-hairline)',
          borderRadius: 12,
          padding: '16px 20px',
          marginBottom: 20,
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <div className="live-dot" />
          <div>
            <div style={{ fontSize: 18, fontWeight: 700, letterSpacing: '-0.02em' }}>
              MuleGuard · Cyberfraud &amp; Mule-Hopping Defense
            </div>
            <div style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>
              {wsConnected ? 'STOMP Live Stream' : 'Connecting to /ws…'} · Active Hop Window: 30 min · Cross-Bank Privacy Bridge
            </div>
          </div>
        </div>

        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 24, alignItems: 'center' }}>
          <Metric label="₹ Intercepted (Cross-Bank)" value={formatInr(metrics?.amountInterceptedInr ?? 0)} accent />
          <Metric label="₹ Lost (Single-Bank Blind Spot)" value={formatInr(metrics?.amountLostSingleBankInr ?? 0)} />
          <Metric label="FREEZE" value={String(metrics?.totalFreeze ?? 0)} />
          <Metric label="WATCH" value={String(metrics?.totalWatch ?? 0)} />
          <Metric label="p99 Latency" value={`${(metrics?.p99LatencyMs ?? 0).toFixed(2)} ms`} />
        </div>

        <div style={{ display: 'flex', gap: 8 }}>
          <button onClick={toggleSim} style={secondaryBtnStyle}>
            {simRunning ? 'Pause Sim' : 'Resume Sim'}
          </button>
          <button onClick={triggerSmurf} disabled={attackBusy} style={primaryBtnStyle}>
            {attackBusy ? 'Injecting…' : 'Inject ₹5L Smurf'}
          </button>
        </div>
      </header>

      {/* Main Workspace: Alert Queue + TreeSHAP Inspector */}
      <div style={{ display: 'grid', gridTemplateColumns: '1.35fr 1fr', gap: 20, alignItems: 'start' }}>
        <section
          style={{
            background: 'var(--bg-panel)',
            border: '1px solid var(--border-hairline)',
            borderRadius: 12,
            overflow: 'hidden',
          }}
        >
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              padding: '14px 18px',
              borderBottom: '1px solid var(--border-hairline)',
            }}
          >
            <span style={{ fontWeight: 600, fontSize: 14 }}>
              Mid-Flight Interception Queue ({filteredAlerts.length})
            </span>
            <div style={{ display: 'flex', gap: 6 }}>
              {(['ALL', 'FREEZE', 'WATCH'] as const).map((tier) => (
                <button
                  key={tier}
                  onClick={() => setFilter(tier)}
                  style={{
                    padding: '5px 10px',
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
            <div style={{ padding: 32, textAlign: 'center', color: 'var(--ink-secondary)', fontSize: 13 }}>
              No flagged transfers yet. Start the simulator or inject a Red-Team attack to inspect alerts.
            </div>
          ) : (
            <div>
              {filteredAlerts.map((item) => {
                const isSelected = selectedAlert?.caseId === item.caseId;
                const isFreeze = item.decision === 'FREEZE';
                return (
                  <div
                    key={item.caseId}
                    onClick={() => setSelectedId(item.caseId)}
                    style={{
                      display: 'grid',
                      gridTemplateColumns: '110px 1fr 110px 80px',
                      alignItems: 'center',
                      gap: 12,
                      padding: '12px 18px',
                      borderBottom: '1px solid var(--border-hairline)',
                      background: isSelected ? 'var(--bg-subtle)' : 'transparent',
                      cursor: 'pointer',
                      fontSize: 13,
                    }}
                  >
                    <span
                      style={{
                        display: 'inline-block',
                        padding: '3px 9px',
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
                      <div className="mono" style={{ fontSize: 12, fontWeight: 600 }}>
                        {item.fromBank} → {item.toBank} · {item.rail}
                      </div>
                      <div className="mono" style={{ fontSize: 11, color: 'var(--ink-secondary)', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                        {item.fromToken.slice(0, 14)}…
                      </div>
                    </div>

                    <div className="tabular" style={{ textAlign: 'right', fontWeight: 600 }}>
                      {formatInr(item.amountInr)}
                    </div>

                    <div className="mono" style={{ textAlign: 'right', fontWeight: 600 }}>
                      {item.score.toFixed(4)}
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>

        {/* Right Detail Panel: TreeSHAP Bars & Policy Overrides */}
        <aside
          style={{
            background: 'var(--bg-panel)',
            border: '1px solid var(--border-hairline)',
            borderRadius: 12,
            padding: 18,
          }}
        >
          <div style={{ fontWeight: 600, fontSize: 14, marginBottom: 12 }}>
            TreeSHAP &amp; Policy Inspector
          </div>

          {!selectedAlert ? (
            <div style={{ fontSize: 13, color: 'var(--ink-secondary)' }}>
              Select an alert row to inspect feature contributions and policy reason codes.
            </div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                <span className="mono" style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>
                  {selectedAlert.caseId} · {selectedAlert.eventId}
                </span>
                {selectedAlert.overridden && (
                  <span
                    title="Automatic FREEZE stepped down to WATCH by auditable policy rule"
                    style={{
                      fontSize: 11,
                      fontWeight: 600,
                      padding: '2px 8px',
                      borderRadius: 999,
                      background: 'var(--warn-bg)',
                      color: 'var(--warn-ink)',
                    }}
                  >
                    Policy Override: Stepped Down to WATCH
                  </span>
                )}
              </div>

              <div>
                <div style={{ fontSize: 11, fontWeight: 600, color: 'var(--ink-secondary)', marginBottom: 6 }}>
                  TOP TREESHAP CONTRIBUTORS
                </div>
                {selectedAlert.topContributors.length === 0 ? (
                  <div style={{ fontSize: 12, color: 'var(--ink-secondary)' }}>No TreeSHAP contributors</div>
                ) : (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                    {selectedAlert.topContributors.map((c) => {
                      const pct = Math.min(100, Math.max(8, (Math.abs(c.shapValue) / 7.5) * 100));
                      return (
                        <div key={c.featureName}>
                          <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 12, marginBottom: 3 }}>
                            <span className="mono">{c.featureName}</span>
                            <span className="mono" style={{ color: 'var(--ink-secondary)' }}>
                              {c.shapValue >= 0 ? '+' : ''}
                              {c.shapValue.toFixed(3)} (val={c.featureValue.toFixed(2)})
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
                <div style={{ fontSize: 11, fontWeight: 600, color: 'var(--ink-secondary)', marginBottom: 6 }}>
                  POLICY REASON CODES
                </div>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                  {selectedAlert.reasonCodes.map((code) => (
                    <span
                      key={code}
                      className="mono"
                      style={{
                        fontSize: 11,
                        padding: '3px 8px',
                        borderRadius: 6,
                        background: 'var(--bg-subtle)',
                        border: '1px solid var(--border-hairline)',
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
      </div>
    </div>
  );
}

function Metric({ label, value, accent }: { label: string; value: string; accent?: boolean }) {
  return (
    <div>
      <div style={{ fontSize: 11, color: 'var(--ink-secondary)', fontWeight: 500 }}>{label}</div>
      <div
        className="mono tabular"
        style={{
          fontSize: 16,
          fontWeight: 700,
          color: accent ? 'var(--safe-ink)' : 'var(--ink-primary)',
        }}
      >
        {value}
      </div>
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

const primaryBtnStyle: React.CSSProperties = {
  padding: '8px 14px',
  borderRadius: 8,
  border: 'none',
  background: 'var(--cta-primary)',
  color: '#fff',
  fontSize: 13,
  fontWeight: 600,
  cursor: 'pointer',
};

const secondaryBtnStyle: React.CSSProperties = {
  padding: '8px 14px',
  borderRadius: 8,
  border: '1px solid var(--border-hairline)',
  background: 'var(--bg-subtle)',
  color: 'var(--ink-primary)',
  fontSize: 13,
  fontWeight: 600,
  cursor: 'pointer',
};
