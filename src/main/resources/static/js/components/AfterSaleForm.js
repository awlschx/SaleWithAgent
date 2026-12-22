/* 售后申请弹窗：只收集售后类型、商品行/数量、原因与用户自述事实；
   是否符合资格、退款金额、状态流转全部由服务端判定（前端不可作为安全边界）。 */
Comps.AfterSaleForm = {
  props: {
    order: { type: Object, required: true },
    /* Agent 操作卡片带来的只读预选（售后类型/商品行/数量）；最终仍由用户检查并点击提交 */
    preset: { type: Object, default: null },
  },
  emits: ['close', 'done'],
  data() {
    return {
      type: 'REFUND_ONLY', items: [], reasonCode: 'NOT_WANTED', reasonText: '',
      opened: false, qualityIssue: false, desc: '', busy: false, key: '',
    };
  },
  computed: {
    received() { return this.order.st === '已完成'; },
    seckill() { return this.order.ot === 1; },
    /* 秒杀订单无论是否已完成都仅支持整单仅退款；普通订单待发货/待收货也固定整单 */
    forceFull() { return this.seckill || !this.received; },
  },
  created() {
    this.key = idempotencyKey();
    const preset = this.preset || {};
    let type = this.received && !this.seckill ? 'RETURN_REFUND' : 'REFUND_ONLY';
    if (!this.forceFull && preset.afterSaleType) {
      type = preset.afterSaleType === 'RETURN_REFUND' && this.received && !this.seckill
        ? 'RETURN_REFUND' : 'REFUND_ONLY';
    }
    if (this.forceFull) type = 'REFUND_ONLY';
    this.type = type;
    this.items = (this.order.items || []).map(i => ({
      orderItemId: i.orderItemId,
      productId: i.id,
      name: i.n || ('商品 ' + i.id),
      spec: i.spec || '',
      price: i.price,
      max: Math.max(1, Number(i.qty) || 1),
      qty: Math.max(1, Number(i.qty) || 1),
      checked: true,
    }));
    if (!this.forceFull && Array.isArray(preset.items) && preset.items.length) {
      let matched = false;
      for (const it of this.items) {
        const req = preset.items.find(r => {
          if (!r) return false;
          if (r.orderItemId != null && it.orderItemId != null) {
            return String(r.orderItemId) === String(it.orderItemId);
          }
          if (r.productId != null) {
            if (String(r.productId) !== String(it.productId)) return false;
            if (r.spec && String(r.spec) !== String(it.spec)) return false;
            return true;
          }
          return false;
        });
        if (req) {
          matched = true;
          it.checked = true;
          const qty = Math.floor(Number(req.quantity));
          if (Number.isFinite(qty) && qty >= 1) it.qty = Math.min(it.max, qty);
        } else {
          it.checked = false;
        }
      }
      /* 预选完全对不上订单行时回退默认全选，避免把用户卡在空选择 */
      if (!matched) this.items.forEach(it => { it.checked = true; });
    }
  },
  methods: {
    close() { if (!this.busy) this.$emit('close'); },
    syncAll() {
      /* 待发货/待收货/秒杀单只支持整单仅退款，前端固定全选且数量取购买数量（服务端仍会再次校验） */
      if (this.forceFull) this.items.forEach(i => { i.checked = true; i.qty = i.max; });
    },
    async submit() {
      if (this.busy) return;
      if (!this.items.length) return toast('订单没有可申请售后的商品');
      const rows = [];
      for (const it of this.items) {
        if (it.orderItemId == null) return toast('订单商品信息缺少售后标识，请刷新页面后重试');
        if (this.forceFull) {
          rows.push({ orderItemId: it.orderItemId, quantity: it.max });
          continue;
        }
        if (!it.checked) continue;
        const qty = Math.floor(Number(it.qty));
        if (!Number.isFinite(qty) || qty < 1 || qty > it.max) return toast('售后数量不合法');
        rows.push({ orderItemId: it.orderItemId, quantity: qty });
      }
      if (!rows.length) return toast('请选择要申请售后的商品');
      if (this.reasonText.length > 500 || this.desc.length > 500) return toast('文字说明最多 500 字');
      this.busy = true;
      try {
        const ticket = await API.applyAfterSale({
          orderNo: this.order.no,
          afterSaleType: this.forceFull ? 'REFUND_ONLY' : this.type,
          items: rows,
          reasonCode: this.reasonCode,
          reasonText: this.reasonText.trim(),
          selfReportedFacts: {
            itemOpened: !!this.opened,
            qualityIssue: !!this.qualityIssue,
            description: this.desc.trim(),
          },
        }, this.key);
        toast('售后申请已提交，等待审核');
        this.$emit('done', ticket);
      } catch (e) {
        toast(e.message || '售后申请提交失败，请稍后重试');
      } finally {
        this.busy = false;
      }
    },
  },
  template: `<div class="mask" @click.self="close"><div class="dlg co as-dlg" role="dialog" aria-label="申请售后"><button class="x" :disabled="busy" @click="close" aria-label="关闭">×</button>
    <h2 style="font-size:18px">申请售后</h2>
    <div class="sp" style="margin-top:6px">订单 {{ order.no }} · {{ order.st }}</div>
    <div class="as-note">
      <template v-if="seckill">秒杀订单仅支持整单「仅退款」，审核通过后库存退回商品库存，资格不恢复且不可再次购买。</template>
      <template v-else-if="!received">当前订单状态仅支持整单「仅退款」，审核通过后订单将取消并退款。</template>
      <template v-else>已签收订单可在签收 7 天内申请仅退款或退货退款；实际资格以服务端审核为准。</template>
    </div>
    <template v-if="received && !seckill">
      <h4>售后类型</h4>
      <div class="opts">
        <button type="button" :class="{on:type==='RETURN_REFUND'}" :disabled="busy" @click="type='RETURN_REFUND'">退货退款</button>
        <button type="button" :class="{on:type==='REFUND_ONLY'}" :disabled="busy" @click="type='REFUND_ONLY'">仅退款</button>
      </div>
    </template>
    <h4>售后商品</h4>
    <div class="as-lines">
      <div class="as-line" v-for="(it, idx) in items" :key="it.orderItemId || idx">
        <label class="as-check">
          <input type="checkbox" v-model="it.checked" :disabled="busy || forceFull">
          <span><b>{{ it.name }}</b><small v-if="it.spec"> {{ it.spec }}</small></span>
        </label>
        <div class="as-line-r">
          <span>¥{{ it.price }} ×</span>
          <input class="as-qty" type="number" min="1" :max="it.max" v-model.number="it.qty" :disabled="busy || forceFull || !it.checked">
          <span class="sp">/ {{ it.max }}</span>
        </div>
      </div>
    </div>
    <h4>申请原因</h4>
    <div class="fm">
      <select v-model="reasonCode" :disabled="busy">
        <option value="NOT_WANTED">不想要了</option>
        <option value="QUALITY_ISSUE">商品质量问题</option>
        <option value="NOT_AS_DESCRIBED">商品与描述不符</option>
        <option value="WRONG_ITEM">少件或发错货</option>
        <option value="OTHER">其他原因</option>
      </select>
      <textarea class="rvta" v-model="reasonText" maxlength="500" :disabled="busy" placeholder="补充说明（选填，最多 500 字）"></textarea>
    </div>
    <h4>用户自述事实（未核验）</h4>
    <div class="as-facts">
      <label class="ck"><input type="checkbox" v-model="opened" :disabled="busy"> 商品已拆封</label>
      <label class="ck"><input type="checkbox" v-model="qualityIssue" :disabled="busy"> 存在质量问题</label>
      <textarea class="rvta" v-model="desc" maxlength="500" :disabled="busy" placeholder="自述补充说明（选填）"></textarea>
    </div>
    <button class="go" style="margin-top:14px;width:100%" :disabled="busy" @click="submit">{{ busy ? '正在提交…' : '提交售后申请' }}</button>
  </div></div>`,
};
