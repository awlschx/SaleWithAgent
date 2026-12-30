/* 管理员控制台：告警历史、确认与静默。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminAlerts = {
    data: () => ({
      list: [], total: 0, page: 1, size: 10,
      status: 'ALL', days: 30, keyword: '',
      loading: false, error: '', auto: true,
      ackDlg: null, ackNote: '', silenceDlg: null,
      silenceMinutes: 60, silenceReason: '', saving: false,
      silenceOptions: [
        { value: 15, label: '15 分钟' }, { value: 60, label: '1 小时' },
        { value: 240, label: '4 小时' }, { value: 1440, label: '24 小时' },
        { value: 10080, label: '7 天' },
      ],
    }),
    computed: { totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); } },
    mounted() {
      this.loadList();
      this.timer = setInterval(() => {
        if (this.auto && !this.loading && !this.ackDlg && !this.silenceDlg) this.loadList(true);
      }, 10000);
    },
    beforeUnmount() { clearInterval(this.timer); },
    methods: {
      canManage() { return this.$root.can('alerts.manage'); },
      async loadList(silent = false) {
        if (this.loading) return;
        this.loading = true;
        if (!silent) this.error = '';
        try {
          const res = await AdminAPI.alerts({
            status: this.status, days: this.days, keyword: this.keyword.trim(),
            page: this.page, size: this.size,
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) {
          if (!silent) this.error = e.message || '告警历史加载失败';
        } finally {
          this.loading = false;
        }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.status = 'ALL'; this.days = 30; this.keyword = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      statusText(a) { return a.status === 'OPEN' ? '未恢复' : '已恢复'; },
      askAck(a) {
        this.ackNote = a.ackNote || '';
        this.ackDlg = { alert: a };
      },
      closeAck() { if (!this.saving) this.ackDlg = null; },
      async submitAck() {
        if (this.saving || !this.ackDlg) return;
        this.saving = true;
        try {
          await AdminAPI.ackAlert(this.ackDlg.alert.id, (this.ackNote || '').trim());
          this.$root.toast('告警已确认，将停止重复提醒');
          this.ackDlg = null;
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '确认失败'); }
        finally { this.saving = false; }
      },
      askSilence(a) {
        this.silenceMinutes = 60;
        this.silenceReason = '';
        this.silenceDlg = { alert: a };
      },
      closeSilence() { if (!this.saving) this.silenceDlg = null; },
      async submitSilence() {
        if (this.saving || !this.silenceDlg) return;
        const reason = (this.silenceReason || '').trim();
        if (!reason) return this.$root.toast('请填写静默原因');
        this.saving = true;
        try {
          await AdminAPI.silenceAlert(this.silenceDlg.alert.id, {
            minutes: this.silenceMinutes, reason,
          });
          this.$root.toast('告警已静默');
          this.silenceDlg = null;
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '静默失败'); }
        finally { this.saving = false; }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>告警历史</h1><p>每 30 秒巡检一次。确认或静默仅停止重复提醒，指标恢复后系统自动关闭告警。</p></div>
        <label class="admin-check"><input type="checkbox" v-model="auto"> 自动刷新</label>
        <button class="admin-btn" :disabled="loading" @click="loadList()">{{ loading ? '加载中…' : '刷新' }}</button>
      </div>
      <div class="admin-filter">
        <select aria-label="状态" v-model="status" @change="search">
          <option value="ALL">全部状态</option><option value="OPEN">未恢复</option><option value="RESOLVED">已恢复</option>
        </select>
        <select aria-label="时间范围" v-model.number="days" @change="search">
          <option :value="7">近 7 天</option><option :value="30">近 30 天</option><option :value="90">近 90 天</option><option :value="365">近 365 天</option>
        </select>
        <input type="search" v-model.trim="keyword" placeholder="告警 key / 类型 / 内容" aria-label="告警 key / 类型 / 内容" @keyup.enter="search">
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>搜索</button>
        <button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList()">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">告警历史加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无告警记录</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>ID</th><th>首次触发</th><th>级别</th><th>告警</th><th>状态</th><th>最近发生 / 恢复</th><th>处置</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="a in list" :key="a.id">
            <td>{{ a.id }}</td>
            <td class="time-cell">{{ $fmtTime(a.firstTriggeredAt) }}</td>
            <td><span class="admin-badge" :class="'sev-' + a.severity">{{ a.severity }}</span></td>
            <td><div><code>{{ a.alertKey }}</code> <span class="admin-muted">{{ a.alertType }}</span></div><div>{{ a.message }}</div></td>
            <td><span class="admin-badge" :class="a.status === 'OPEN' ? 'frozen' : 'normal'">{{ statusText(a) }}</span></td>
            <td class="time-cell">{{ $fmtTime(a.lastSeenAt) }}<template v-if="a.resolvedAt"><br>恢复：{{ $fmtTime(a.resolvedAt) }}</template></td>
            <td>
              <template v-if="a.status === 'OPEN'">
                <span v-if="a.acked" class="admin-badge normal">已确认{{ a.ackedByName ? ' · ' + a.ackedByName : '' }}</span>
                <span v-if="a.silenced" class="admin-badge frozen">静默中</span>
                <span v-if="!a.acked && !a.silenced" class="admin-badge">未处置</span>
                <div v-if="a.acked && a.ackNote" class="admin-muted">{{ a.ackNote }}</div>
                <div v-if="a.silenced" class="admin-muted">至 {{ $fmtTime(a.silencedUntil) }}</div>
              </template>
              <span v-else class="admin-muted">—</span>
            </td>
            <td>
              <template v-if="a.status === 'OPEN' && canManage()">
                <div class="admin-alert-actions">
                  <button v-if="!a.acked" class="admin-btn small" @click="askAck(a)">确认</button>
                  <button class="admin-btn small" @click="askSilence(a)">静默</button>
                </div>
              </template>
              <span v-else-if="a.status === 'OPEN'" class="admin-muted">只读</span>
              <span v-else class="admin-muted">—</span>
            </td>
          </tr>
        </tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0">
        <span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>

      <div v-if="ackDlg" v-layer class="admin-mask top" @click.self="closeAck"><div class="admin-modal" role="dialog">
        <div class="admin-modal-head"><h2>确认告警</h2><button class="admin-x" :disabled="saving" @click="closeAck">×</button></div>
        <p>{{ ackDlg.alert.message }}</p>
        <div class="admin-note">确认后，在指标恢复前，飞书将停止发送此告警的重复提醒。</div>
        <label class="admin-field wide"><span>确认备注（可选）</span><input v-model.trim="ackNote" maxlength="255" placeholder="例如：已安排排查活动库存" :disabled="saving"></label>
        <div class="admin-modal-actions"><button class="admin-btn" :disabled="saving" @click="closeAck">取消</button><button class="admin-btn primary" :disabled="saving" @click="submitAck">{{ saving ? '提交中…' : '确认告警' }}</button></div>
      </div></div>

      <div v-if="silenceDlg" v-layer class="admin-mask top" @click.self="closeSilence"><div class="admin-modal" role="dialog">
        <div class="admin-modal-head"><h2>静默告警</h2><button class="admin-x" :disabled="saving" @click="closeSilence">×</button></div>
        <p>{{ silenceDlg.alert.message }}</p>
        <div class="admin-note">静默到期后，若告警仍未恢复，飞书将继续发送提醒。</div>
        <div class="admin-form-grid">
          <label class="admin-field"><span>静默时长</span><select v-model.number="silenceMinutes" :disabled="saving"><option v-for="o in silenceOptions" :key="o.value" :value="o.value">{{ o.label }}</option></select></label>
          <label class="admin-field wide"><span>静默原因</span><input v-model.trim="silenceReason" maxlength="255" placeholder="必填，例如：已知晓，正在处理" :disabled="saving"></label>
        </div>
        <div class="admin-modal-actions"><button class="admin-btn" :disabled="saving" @click="closeSilence">取消</button><button class="admin-btn primary" :disabled="saving" @click="submitSilence">{{ saving ? '提交中…' : '确认静默' }}</button></div>
      </div></div>
    </div>`,
  };
})();
