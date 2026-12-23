Comps.AddressPanel = {
  data: () => ({ editing: null, focusAddressId: '' }),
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
    del(id) { return Addr.del(id); },
    setDef(a) { return Addr.setDefault(a.id); },
  },
  template: `<div><div class="empty" v-if="!S.addrs.length&&!editing">还没有收货地址，添加一个吧</div>
    <div class="ads"><div class="ad" :class="{def:a.def, focus: focusAddressId===String(a.id)}" :data-address-id="a.id" v-for="a in S.addrs" :key="a.id"><div><b>{{ a.name }}</b> {{ a.phone }}<em v-if="a.def">默认</em></div><div>{{ a.region }} {{ a.detail }}</div>
      <div class="ab"><a @click="editing=a">编辑</a><a @click="del(a.id)">删除</a><a v-if="!a.def" @click="setDef(a)">设为默认</a></div></div></div>
    <addr-form v-if="editing" :key="editing.id||'new'" :value="editing" @save="save" @cancel="editing=null"></addr-form>
    <button class="b2" style="padding:8px 24px;border-radius:4px" :disabled="S.pending.address" v-else @click="editing={}">新增收货地址</button></div>`,
};
