Comps.AddressPanel = {
  data: () => ({ editing: null, removing: null, focusAddressId: '' }),
  async mounted() {
    const preset = Store.uiPreset;
    const needFresh = preset && ['address_edit', 'address_delete', 'address_set_default'].includes(preset.kind);
    if (Store.user && (!Store.addrs.length || needFresh)) {
      try { await Addr.load(); } catch (e) {}
    }
    this.consumeUiPreset();
  },
  methods: {
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || !['address_create', 'address_edit', 'address_delete', 'address_set_default'].includes(p.kind)) return;
      Store.uiPreset = null;
      if (p.kind === 'address_create') { this.editing = {}; return; }
      if (p.kind === 'address_edit' && p.addressId == null) return;
      if (p.addressId == null) { toast('缺少地址信息，请重新咨询'); return; }
      const target = Store.addrs.find(a => String(a.id) === String(p.addressId));
      if (!target) { toast('未找到该收货地址，请刷新后重试'); return; }
      if (p.kind === 'address_edit') { this.editing = target; return; }
      this.focusAddressId = String(target.id);
      this.$nextTick(() => {
        const el = Array.from(document.querySelectorAll('.ad'))
          .find(node => node.dataset && node.dataset.addressId === this.focusAddressId);
        if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
        if (p.kind === 'address_set_default' && target.def) toast('该地址已是默认地址');
      });
    },
    async save(a) {
      const id = await Addr.save(a);
      if (id != null) { this.editing = null; toast('地址已保存'); }
    },
    async remove() {
      if (!this.removing || Store.pending.address) return;
      const id = this.removing.id;
      await Addr.del(id);
      if (!Store.addrs.some(a => a.id === id)) this.removing = null;
    },
    setDef(a) { return Addr.setDefault(a.id); },
  },
  template: `<div>
    <div class="state-box" v-if="!S.addrs.length&&!editing">
      <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M12 21s-7-5.6-7-11a7 7 0 1 1 14 0c0 5.4-7 11-7 11z"/><circle cx="12" cy="10" r="2.5"/></svg></span>
      <div class="state-title">尚未添加收货地址</div>
      <div class="state-sub">添加常用收货地址后，普通下单与限时秒杀均可一键选用</div>
      <button class="state-btn" type="button" :disabled="S.pending.address" @click="editing={}">+ 新增收货地址</button>
    </div>

    <div class="ads" v-if="S.addrs.length">
      <div class="ad" :class="{def:a.def, focus: focusAddressId===String(a.id)}" :data-address-id="a.id" v-for="a in S.addrs" :key="a.id">
        <div class="ad-top"><b>{{ a.name }}</b> <span class="sp">{{ a.phone }}</span><em v-if="a.def">默认</em></div>
        <div class="ad-addr">{{ a.region }} {{ a.detail }}</div>
        <div class="ab">
          <button @click="editing=a">编辑</button>
          <button @click="removing=a">删除</button>
          <button v-if="!a.def" :disabled="S.pending.address" @click="setDef(a)">设为默认</button>
        </div>
      </div>
    </div>

    <button class="go" type="button" v-if="S.addrs.length" :disabled="S.pending.address" @click="editing={}">+ 新增收货地址</button>
    <shop-dialog v-if="editing" :title="editing.id?'编辑收货地址':'新增收货地址'" :busy="S.pending.address" @dismiss="editing=null">
      <addr-form :key="editing.id||'new'" :value="editing" @save="save" @cancel="editing=null"></addr-form>
    </shop-dialog>
    <shop-dialog v-if="removing" title="删除收货地址？" :busy="S.pending.address" @dismiss="removing=null">
      <p>{{removing.name}} · {{removing.region}} {{removing.detail}}</p>
      <template #footer>
        <button class="shop-secondary" :disabled="S.pending.address" @click="removing=null">保留地址</button>
        <button class="shop-primary" :disabled="S.pending.address" @click="remove">确认删除</button>
      </template>
    </shop-dialog>
  </div>`,
};
