/* 帮助中心：官方客服 / 举报中心 / 意见反馈，内容与提交全部走服务端。 */
Comps.HelpCenter = {
  data() {
    return {
      loading: false, error: '', busy: false,
      contact: null,
      report: { type: '商品问题', target: '', content: '' },
      feedback: { type: '功能建议', content: '', contact: '' },
    };
  },
  computed: {
    k() { return Store.help; },
    title() {
      return { service: '官方客服', report: '举报中心', feedback: '意见反馈' }[this.k] || '帮助中心';
    },
  },
  watch: { k(v) { this.enter(v); } },
  mounted() { this.enter(this.k); },
  methods: {
    close() { if (!this.busy) Store.help = null; },
    enter(k) {
      this.error = '';
      if (k === 'service') this.loadContact();
    },
    async loadContact() {
      this.loading = true;
      try { this.contact = await API.getSupportContact(); }
      catch (e) { this.error = e.message || '客服信息暂不可用'; }
      finally { this.loading = false; }
    },
    async submitReport() {
      if (this.busy) return;
      if (!this.report.content.trim()) return toast('请填写举报内容');
      this.busy = true;
      try {
        await API.submitReport({ ...this.report, content: this.report.content.trim() });
        toast('举报已提交，我们会尽快核实');
        Store.help = null;
      } catch (e) { toast(e.message || '提交失败，请稍后重试'); }
      finally { this.busy = false; }
    },
    async submitFeedback() {
      if (this.busy) return;
      if (!this.feedback.content.trim()) return toast('请填写反馈内容');
      this.busy = true;
      try {
        await API.submitFeedback({ ...this.feedback, content: this.feedback.content.trim() });
        toast('感谢反馈，我们会认真看');
        Store.help = null;
      } catch (e) { toast(e.message || '提交失败，请稍后重试'); }
      finally { this.busy = false; }
    },
  },
  template: `<div class="mask" @click.self="close"><div class="dlg co" role="dialog"><button class="x" :disabled="busy" @click="close" aria-label="关闭">×</button>
    <h2 style="font-size:18px">{{ title }}</h2>

    <template v-if="k==='service'">
      <div class="empty" v-if="loading">正在加载客服信息…</div>
      <div class="empty" v-else-if="error">{{ error }}</div>
      <template v-else-if="contact">
        <div class="hc-row"><span>服务时间</span><b>{{ contact.serviceHours || '9:00 - 21:00' }}</b></div>
        <div class="hc-row"><span>客服电话</span><b>{{ contact.phone || '暂未提供' }}</b></div>
        <div class="hc-row"><span>客服微信</span><b>{{ contact.wechat || '暂未提供' }}</b></div>
        <div class="hc-row"><span>客服邮箱</span><b>{{ contact.email || '暂未提供' }}</b></div>
        <div class="sp" style="margin-top:10px">售后问题可在「我的-我的售后」查看进度；其他问题也可以走「意见反馈」留言。</div>
      </template>
    </template>

    <template v-else-if="k==='report'">
      <div class="fm" style="margin-top:12px">
        <div><div class="sp" style="margin-bottom:6px">举报类型</div><select v-model="report.type"><option>商品问题</option><option>虚假宣传</option><option>违规内容</option><option>其他</option></select></div>
        <div><div class="sp" style="margin-bottom:6px">涉及订单号或商品ID（选填）</div><input type="text" v-model.trim="report.target" placeholder="例如 SG2026... 或商品 12"></div>
        <div><div class="sp" style="margin-bottom:6px">举报内容</div><textarea class="rvta" v-model="report.content" maxlength="500" placeholder="请描述具体情况，便于我们核实"></textarea></div>
      </div>
      <button class="go" style="margin-top:14px;width:100%" :disabled="busy" @click="submitReport">{{ busy ? '正在提交…' : '提交举报' }}</button>
    </template>

    <template v-else>
      <div class="fm" style="margin-top:12px">
        <div><div class="sp" style="margin-bottom:6px">反馈类型</div><select v-model="feedback.type"><option>功能建议</option><option>使用问题</option><option>界面体验</option><option>其他</option></select></div>
        <div><div class="sp" style="margin-bottom:6px">反馈内容</div><textarea class="rvta" v-model="feedback.content" maxlength="500" placeholder="说说你遇到的问题或建议"></textarea></div>
        <div><div class="sp" style="margin-bottom:6px">联系方式（选填）</div><input type="text" v-model.trim="feedback.contact" placeholder="手机号或邮箱，方便我们回复你"></div>
      </div>
      <button class="go" style="margin-top:14px;width:100%" :disabled="busy" @click="submitFeedback">{{ busy ? '正在提交…' : '提交反馈' }}</button>
    </template>
  </div></div>`,
};
