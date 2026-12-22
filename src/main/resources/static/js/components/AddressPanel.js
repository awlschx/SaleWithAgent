Comps.AddressPanel = {
  data: () => ({ editing: null }),
  async mounted() {
    if (Store.user && !Store.addrs.length) {
      try { await Addr.load(); } catch (e) {}
    }
    this.consumeUiPreset();
  },
  methods: {
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || p.kind !== 'address_edit') return;
      Store.uiPreset = null;
      if (p.addressId == null) return;
      const target = Store.addrs.find(a => String(a.id) === String(p.addressId));
      if (target) this.editing = target;
      else toast('未找到该收货地址，请刷新后重试');
    },
    async save(a) {
      const id = await Addr.save(a);
      if (id != null) { this.editing = null; toast('地址已保存'); }
    },
    del(id) { return Addr.del(id); },
    setDef(a) { return Addr.setDefault(a.id); },
  },
  template: `<div><div class="empty" v-if="!S.addrs.length&&!editing">还没有收货地址，添加一个吧</div>
    <div class="ads"><div class="ad" :class="{def:a.def}" v-for="a in S.addrs" :key="a.id"><div><b>{{ a.name }}</b> {{ a.phone }}<em v-if="a.def">默认</em></div><div>{{ a.region }} {{ a.detail }}</div>
      <div class="ab"><a @click="editing=a">编辑</a><a @click="del(a.id)">删除</a><a v-if="!a.def" @click="setDef(a)">设为默认</a></div></div></div>
    <addr-form v-if="editing" :key="editing.id||'new'" :value="editing" @save="save" @cancel="editing=null"></addr-form>
    <button class="b2" style="padding:8px 24px;border-radius:4px" :disabled="S.pending.address" v-else @click="editing={}">新增收货地址</button></div>`,
};
