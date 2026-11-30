// Grafana panellərini (dashboards/*.json) yaradır. Paneli dəyişmək üçün bu faylı redaktə edin və işə salın:
//   node infra/monitoring/grafana/gen-dashboards.cjs
// JSON əl ilə redaktə olunmur: Grafana-da edilən dəyişikliklər saxlanmır (allowUiUpdates: false).
const fs = require('fs');
const path = require('path');

const DS = { type: 'prometheus', uid: 'prometheus' };
let nextId = 1;

function panel(title, exprs, { type = 'timeseries', unit = 'short', w = 12, h = 8, min, max, thresholds, stack, legend, decimals } = {}) {
  const targets = exprs.map(([expr, legendFormat], i) => ({
    datasource: DS, expr, legendFormat: legendFormat || '__auto', refId: String.fromCharCode(65 + i),
  }));
  const defaults = { unit };
  if (min !== undefined) defaults.min = min;
  if (max !== undefined) defaults.max = max;
  if (decimals !== undefined) defaults.decimals = decimals;
  if (thresholds) {
    defaults.thresholds = {
      mode: 'absolute',
      steps: [{ color: 'green', value: null }, ...thresholds.map(([value, color]) => ({ color, value }))],
    };
    defaults.color = { mode: 'thresholds' };
  }
  if (type === 'timeseries') {
    defaults.custom = { lineWidth: 2, fillOpacity: stack ? 30 : 10, showPoints: 'never', stacking: { mode: stack ? 'normal' : 'none' } };
    if (thresholds) {
      defaults.color = { mode: 'palette-classic' };
      defaults.custom.thresholdsStyle = { mode: 'dashed' };
    }
  }
  const options = type === 'timeseries'
    ? { legend: { displayMode: legend || 'list', placement: 'bottom', calcs: legend === 'table' ? ['mean', 'max', 'lastNotNull'] : [] }, tooltip: { mode: 'multi', sort: 'desc' } }
    : type === 'stat'
      ? { reduceOptions: { calcs: ['lastNotNull'], fields: '', values: false }, colorMode: 'value', graphMode: 'none', textMode: 'value' }
      : type === 'gauge'
        ? { reduceOptions: { calcs: ['lastNotNull'], fields: '', values: false }, showThresholdMarkers: true }
        : type === 'bargauge'
          ? { reduceOptions: { calcs: ['lastNotNull'], fields: '', values: false }, orientation: 'horizontal', displayMode: 'gradient' }
          : {};
  return { id: nextId++, type, title, datasource: DS, targets, fieldConfig: { defaults, overrides: [] }, options, gridPos: { w, h } };
}

function row(title) {
  return { id: nextId++, type: 'row', title, collapsed: false, panels: [], gridPos: { w: 24, h: 1 } };
}

// Panelləri soldan sağa, yuxarıdan aşağı düzür
function layout(panels) {
  let x = 0, y = 0, rowH = 0;
  for (const p of panels) {
    if (x + p.gridPos.w > 24 || p.type === 'row') { x = 0; y += rowH; rowH = 0; }
    p.gridPos.x = x; p.gridPos.y = y;
    x += p.gridPos.w; rowH = Math.max(rowH, p.gridPos.h);
    if (p.type === 'row') { x = 0; y += p.gridPos.h; rowH = 0; }
  }
  return panels;
}

function dashboard(uid, title, panels, { refresh = '30s', from = 'now-6h', variables = [] } = {}) {
  nextId = 1;
  return {
    uid, title, tags: ['tapstamp'], timezone: 'Asia/Baku', schemaVersion: 41, version: 1, editable: false,
    refresh, time: { from, to: 'now' }, graphTooltip: 1,
    templating: { list: variables },
    panels: layout(panels),
  };
}

const UP = 'up{job="tapstamp-backend"}';
const HTTP = 'http_server_requests_seconds';
const NOT_ACTUATOR = 'uri!~"/actuator.*"';

const server = () => dashboard('tapstamp-server', 'Server', [
  panel('CPU', [['100 * (1 - avg(rate(node_cpu_seconds_total{mode="idle"}[$__rate_interval])))', 'CPU']], { type: 'gauge', unit: 'percent', w: 6, h: 6, min: 0, max: 100, thresholds: [[70, 'orange'], [90, 'red']] }),
  panel('RAM', [['100 * (1 - node_memory_MemAvailable_bytes / node_memory_MemTotal_bytes)', 'RAM']], { type: 'gauge', unit: 'percent', w: 6, h: 6, min: 0, max: 100, thresholds: [[80, 'orange'], [90, 'red']] }),
  panel('Disk (/)', [['100 * (1 - node_filesystem_avail_bytes{mountpoint="/"} / node_filesystem_size_bytes{mountpoint="/"})', 'Disk']], { type: 'gauge', unit: 'percent', w: 6, h: 6, min: 0, max: 100, thresholds: [[75, 'orange'], [85, 'red']] }),
  panel('İşləmə müddəti', [['time() - node_boot_time_seconds', 'Uptime']], { type: 'stat', unit: 's', w: 6, h: 6, decimals: 0 }),
  panel('CPU istifadəsi', [['100 * (1 - avg(rate(node_cpu_seconds_total{mode="idle"}[$__rate_interval])))', 'CPU'], ['100 * avg(rate(node_cpu_seconds_total{mode="iowait"}[$__rate_interval]))', 'Diski gözləmə (iowait)']], { unit: 'percent', min: 0, max: 100, thresholds: [[90, 'red']] }),
  panel('Yük (load average)', [['node_load1', '1 dəq'], ['node_load5', '5 dəq'], ['count(node_cpu_seconds_total{mode="idle"})', 'Nüvə sayı']]),
  panel('Yaddaş', [['node_memory_MemTotal_bytes - node_memory_MemAvailable_bytes', 'İstifadə olunur'], ['node_memory_MemTotal_bytes', 'Cəmi'], ['node_memory_SwapTotal_bytes - node_memory_SwapFree_bytes', 'Swap']], { unit: 'bytes', min: 0 }),
  panel('Disk doluluğu', [['100 * (1 - node_filesystem_avail_bytes{fstype!~"tmpfs|overlay|squashfs"} / node_filesystem_size_bytes{fstype!~"tmpfs|overlay|squashfs"})', '{{mountpoint}}']], { unit: 'percent', min: 0, max: 100, thresholds: [[85, 'red']] }),
  panel('Şəbəkə', [['sum(rate(node_network_receive_bytes_total{device!~"lo|veth.*|br-.*|docker.*"}[$__rate_interval]))', 'Gələn'], ['-sum(rate(node_network_transmit_bytes_total{device!~"lo|veth.*|br-.*|docker.*"}[$__rate_interval]))', 'Gedən']], { unit: 'Bps' }),
  panel('Disk oxuma/yazma', [['sum(rate(node_disk_read_bytes_total[$__rate_interval]))', 'Oxuma'], ['-sum(rate(node_disk_written_bytes_total[$__rate_interval]))', 'Yazma']], { unit: 'Bps' }),

  panel('Konteyner CPU', [['sum by (container_label_com_docker_compose_service) (rate(container_cpu_usage_seconds_total[$__rate_interval])) * 100', '{{container_label_com_docker_compose_service}}']], { unit: 'percent', legend: 'table' }),
  panel('Konteyner RAM', [['sum by (container_label_com_docker_compose_service) (container_memory_working_set_bytes)', '{{container_label_com_docker_compose_service}}']], { unit: 'bytes', legend: 'table' }),
]);

const app = () => dashboard('tapstamp-app', 'Tətbiq', [
  panel('Backend', [[`sum(${UP})`, 'İşləyən nüsxə']], { type: 'stat', w: 4, h: 5, thresholds: [[0, 'red'], [1, 'green']] }),
  panel('Sorğu / san', [[`sum(rate(${HTTP}_count{${NOT_ACTUATOR}}[$__rate_interval]))`, 'RPS']], { type: 'stat', unit: 'reqps', w: 5, h: 5, decimals: 2 }),
  panel('p95 cavab vaxtı', [[`histogram_quantile(0.95, sum by (le) (rate(${HTTP}_bucket{${NOT_ACTUATOR}}[5m])))`, 'p95']], { type: 'stat', unit: 's', w: 5, h: 5, thresholds: [[0.5, 'orange'], [1.5, 'red']] }),
  panel('Server xətaları (5xx)', [[`100 * sum(rate(${HTTP}_count{status=~"5.."}[5m])) / (clamp_min(sum(rate(${HTTP}_count{${NOT_ACTUATOR}}[5m])), 0.001)) or vector(0)`, '5xx']], { type: 'stat', unit: 'percent', w: 5, h: 5, decimals: 2, thresholds: [[1, 'orange'], [5, 'red']] }),
  panel('JVM heap', [['100 * sum(jvm_memory_used_bytes{area="heap"}) / sum(jvm_memory_max_bytes{area="heap"} > 0)', 'Heap']], { type: 'gauge', unit: 'percent', w: 5, h: 5, min: 0, max: 100, thresholds: [[75, 'orange'], [90, 'red']] }),

  panel('Sorğular (status üzrə)', [[`sum by (status) (rate(${HTTP}_count{${NOT_ACTUATOR}}[$__rate_interval]))`, '{{status}}']], { unit: 'reqps', stack: true }),
  panel('Cavab vaxtı', [[`histogram_quantile(0.5, sum by (le) (rate(${HTTP}_bucket{${NOT_ACTUATOR}}[$__rate_interval])))`, 'p50'], [`histogram_quantile(0.95, sum by (le) (rate(${HTTP}_bucket{${NOT_ACTUATOR}}[$__rate_interval])))`, 'p95'], [`histogram_quantile(0.99, sum by (le) (rate(${HTTP}_bucket{${NOT_ACTUATOR}}[$__rate_interval])))`, 'p99']], { unit: 's', min: 0 }),
  panel('Ən yavaş endpoint-lər (p95, son 1 saat)', [[`topk(10, histogram_quantile(0.95, sum by (le, method, uri) (rate(${HTTP}_bucket{${NOT_ACTUATOR}}[1h]))))`, '{{method}} {{uri}}']], { type: 'bargauge', unit: 's', w: 12, h: 9 }),
  panel('Ən çox xəta verən endpoint-lər (son 1 saat)', [[`topk(10, sum by (method, uri, status) (increase(${HTTP}_count{status=~"[45]..",${NOT_ACTUATOR}}[1h])) > 0)`, '{{status}} {{method}} {{uri}}']], { type: 'bargauge', unit: 'short', w: 12, h: 9, decimals: 0 }),

  panel('JVM yaddaşı', [['sum by (instance) (jvm_memory_used_bytes{area="heap"})', 'Heap {{instance}}'], ['sum by (instance) (jvm_memory_used_bytes{area="nonheap"})', 'Non-heap {{instance}}'], ['sum by (instance) (jvm_memory_max_bytes{area="heap"} > 0)', 'Heap limiti']], { unit: 'bytes', min: 0 }),
  panel('GC fasilələri', [['sum by (instance) (rate(jvm_gc_pause_seconds_sum[$__rate_interval]))', '{{instance}}']], { unit: 's', min: 0 }),
  panel('Baza bağlantıları (Hikari)', [['sum(hikaricp_connections_active)', 'Aktiv'], ['sum(hikaricp_connections_idle)', 'Boş'], ['sum(hikaricp_connections_pending)', 'Gözləyən']], { min: 0 }),
  panel('Bağlantı alma vaxtı (orta)', [['sum(rate(hikaricp_connections_acquire_seconds_sum[$__rate_interval])) / clamp_min(sum(rate(hikaricp_connections_acquire_seconds_count[$__rate_interval])), 0.001)', 'Orta']], { unit: 's', min: 0 }),
  panel('Thread-lər', [['sum by (instance) (jvm_threads_live_threads)', '{{instance}}']], { min: 0 }),
  panel('Proses CPU', [['100 * avg by (instance) (process_cpu_usage)', '{{instance}}']], { unit: 'percent', min: 0 }),
]);

const TENANT_VAR = {
  name: 'tenant', label: 'Şirkət', type: 'query', datasource: DS, multi: true, includeAll: true, allValue: '.*',
  query: { query: 'label_values(tapstamp_stamp_claims_total, tenant)', refId: 'tenant' }, refresh: 2, sort: 1,
  current: { selected: true, text: ['All'], value: ['$__all'] },
};

const business = () => dashboard('tapstamp-business', 'Biznes', [
  panel('Möhürlər (seçilmiş dövr)', [['sum(increase(tapstamp_stamp_claims_total{result="OK",tenant=~"$tenant"}[$__range])) or vector(0)', 'Möhür']], { type: 'stat', w: 6, h: 5, decimals: 0 }),
  panel('Rədd edilən cəhdlər', [['sum(increase(tapstamp_stamp_claims_total{result!="OK",tenant=~"$tenant"}[$__range])) or vector(0)', 'Rədd']], { type: 'stat', w: 6, h: 5, decimals: 0, thresholds: [[50, 'orange']] }),
  panel('Hədiyyə istifadəsi', [['sum(increase(tapstamp_giftcard_redemptions_total{tenant=~"$tenant"}[$__range])) or vector(0)', 'Hədiyyə']], { type: 'stat', w: 6, h: 5, decimals: 0 }),
  panel('SMS (göndərilən / xəta)', [['sum(increase(tapstamp_sms_messages_total{status="SENT"}[$__range])) or vector(0)', 'Göndərildi'], ['sum(increase(tapstamp_sms_messages_total{status="FAILED"}[$__range])) or vector(0)', 'Xəta']], { type: 'stat', w: 6, h: 5, decimals: 0 }),
  panel('Möhürlər (şirkət üzrə, saatlıq)', [['sum by (tenant) (increase(tapstamp_stamp_claims_total{result="OK",tenant=~"$tenant"}[1h]))', '{{tenant}}']], { stack: true, decimals: 0, w: 24 }),
  panel('Rədd səbəbləri', [['sum by (result) (increase(tapstamp_stamp_claims_total{result!="OK",tenant=~"$tenant"}[$__range])) > 0', '{{result}}']], { type: 'bargauge', w: 12, h: 8, decimals: 0 }),
  panel('Şirkətlər (möhür, seçilmiş dövr)', [['sort_desc(sum by (tenant) (increase(tapstamp_stamp_claims_total{result="OK",tenant=~"$tenant"}[$__range])) > 0)', '{{tenant}}']], { type: 'bargauge', w: 12, h: 8, decimals: 0 }),
  panel('SMS (məqsəd üzrə, saatlıq)', [['sum by (purpose, status) (increase(tapstamp_sms_messages_total[1h]))', '{{purpose}} {{status}}']], { stack: true, decimals: 0, w: 24 }),
], { refresh: '1m', from: 'now-24h', variables: [TENANT_VAR] });

const out = path.join(__dirname, 'dashboards');
fs.mkdirSync(out, { recursive: true });
for (const [file, build] of [['server.json', server], ['app.json', app], ['business.json', business]]) {
  fs.writeFileSync(path.join(out, file), JSON.stringify(build(), null, 2) + '\n');
  console.log('yazıldı:', file);
}
