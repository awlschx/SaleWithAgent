/* 消息中心：左侧 3 列列出发消息的人，右侧 7 列显示该人的消息。 */
Comps.MessagesView = {
  data() {
    return {
      threads: [], threadsLoading: false, threadsError: '', threadsPage: 1, threadsHasMore: false,
      activeId: '', msgs: [], msgsLoading: false, msgsError: '', msgsPage: 1, msgsHasMore: false,
      unread: 0,
    };
  },
  computed: {
    cur() { return this.threads.find(t => t.id === this.activeId) || null; },
  },
  mounted() { this.loadThreads(true); this.loadUnread(); },
  methods: {
    uniq(list) {
      const seen = new Set();
      return list.filter(x => (seen.has(x.id) ? false : (seen.add(x.id), true)));
    },
    typeText(t) { return ({ ORDER: '订单通知', COUPON: '优惠活动', SUPPORT: '客服提醒', SYSTEM: '系统公告' })[t] || '系统通知'; },
    async loadUnread() {
      try {
        const res = await API.getUnreadCount();
        const n = Number(res?.count);
        this.unread = Number.isFinite(n) ? n : 0;
      } catch (e) {}
    },
    async loadThreads(reset) {
      if (this.threadsLoading) return;
      if (reset) { this.threadsPage = 1; this.threadsError = ''; }
      this.threadsLoading = true;
      try {
        const res = await API.getMessageThreads({ page: this.threadsPage, size: 20 });
        this.threads = reset ? res.items : this.uniq([...this.threads, ...res.items]);
        this.threadsHasMore = res.hasMore && res.items.length > 0;
        if (!this.activeId && this.threads.length) this.open(this.threads[0].id);
      } catch (e) {
        this.threadsError = e.message || '消息列表加载失败';
      } finally {
        this.threadsLoading = false;
      }
    },
    onThreadsScroll(e) {
      const el = e.target;
      if (el.scrollTop + el.clientHeight >= el.scrollHeight - 24 && this.threadsHasMore && !this.threadsLoading) {
        this.threadsPage += 1;
        this.loadThreads(false);
      }
    },
    async open(id) {
      if (this.activeId === id) return;
      this.activeId = id;
      this.msgs = []; this.msgsPage = 1; this.msgsHasMore = false; this.msgsError = '';
      const t = this.threads.find(x => x.id === id);
      if (t && t.unread) {
        t.unread = 0;
        this.unread = Math.max(0, this.unread - 1);
        API.markThreadRead(id).catch(() => {});
      }
      await this.loadMsgs(true);
    },
    async loadMsgs(reset) {
      if (!this.activeId || this.msgsLoading) return;
      if (reset) this.msgsPage = 1;
      this.msgsLoading = true;
      try {
        const res = await API.getThreadMessages(this.activeId, { page: this.msgsPage, size: 20 });
        this.msgs = reset ? res.items : this.uniq([...this.msgs, ...res.items]);
        this.msgsHasMore = res.hasMore && res.items.length > 0;
      } catch (e) {
        this.msgsError = e.message || '消息详情加载失败';
      } finally {
        this.msgsLoading = false;
      }
    },
    moreMsgs() { this.msgsPage += 1; this.loadMsgs(false); },
    async openMsg(m) {
      if (!m.read) {
        m.read = true;
        this.unread = Math.max(0, this.unread - 1);
        API.markMessageRead(m.id).catch(() => {});
      }
      switch (m.linkType) {
        case 'SUPPORT': return go('#/support');
        case 'ORDER': return go('#/me/orders');
        case 'COUPON': return go('#/me/coupons');
        case 'PRODUCT': return m.linkTarget ? go('#/item/' + m.linkTarget) : null;
        default: return null;
      }
    },
  },
  template: `<div class="w pg">
  <div class="crumb"><a @click="go('#/')">首页</a> / <span>消息中心</span></div>

  <div class="mc-wrap">
    <aside class="mc-col">
      <div class="mc-hd"><h3>消息通知</h3><small v-if="unread" style="color:var(--pr);font-weight:600">{{ unread }} 条未读</small><small v-else>全部已读</small></div>
      <div class="mc-list" @scroll="onThreadsScroll">
        <div class="mc-thread" v-for="t in threads" :key="t.id" :class="{on:t.id===activeId}" @click="open(t.id)">
          <span class="mc-av" :class="(t.type||'').toLowerCase()">{{ (t.name || '系')[0] }}</span>
          <span class="mc-thread-main">
            <span class="mc-thread-top"><b>{{ t.name }}</b><i>{{ t.updatedAt ? day(t.updatedAt) : '' }}</i></span>
            <span class="mc-thread-last">{{ t.lastMessage || '暂无消息' }}</span>
          </span>
          <em class="mc-badge" v-if="t.unread">{{ t.unread > 99 ? '99+' : t.unread }}</em>
        </div>

        <div v-if="threadsLoading && !threads.length" style="padding:8px;display:grid;gap:10px">
          <div v-for="n in 4" :key="'mts-'+n" style="display:flex;gap:10px;align-items:center;padding:8px"><span class="skel" style="width:38px;height:38px;border-radius:12px;flex:none"></span><div style="flex:1;display:grid;gap:6px"><span class="skel skel-line" style="width:55%"></span><span class="skel skel-line sm" style="width:85%"></span></div></div>
        </div>
        <div class="state-box" v-else-if="threadsError" style="padding:36px 12px">
          <div class="state-title">加载失败</div>
          <div class="state-sub">{{ threadsError }}</div>
          <button class="state-btn" type="button" @click="loadThreads(true)">重试</button>
        </div>
        <div class="state-box" v-else-if="!threads.length" style="padding:44px 12px">
          <span class="state-ico"><svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9"/><path d="M13.73 21a2 2 0 0 1-3.46 0"/></svg></span>
          <div class="state-title">暂无站内消息</div>
          <div class="state-sub">订单动态与服务提醒会第一时间出现在这里</div>
        </div>
      </div>
    </aside>

    <section class="mc-col">
      <div class="mc-hd">
        <h3 v-if="cur">{{ cur.name }}<em class="mc-tag">{{ typeText(cur.type) }}</em></h3>
        <h3 v-else>消息详情</h3>
        <small>{{ cur ? typeText(cur.type) : '从左侧选择通知分类' }}</small>
      </div>

      <div class="mc-body" v-if="cur">
        <div class="mc-msg" v-for="m in msgs" :key="m.id" :class="{unread:!m.read}" @click="openMsg(m)">
          <div class="mc-msg-top"><b>{{ m.title || '通知' }}</b><i>{{ m.at ? fmtTime(m.at).slice(5,16) : '' }}</i></div>
          <div class="mc-msg-text">{{ m.content }}</div>
          <a class="rvlink" v-if="m.linkType">前往查看 ›</a>
        </div>

        <div v-if="msgsLoading && !msgs.length" style="display:grid;gap:10px">
          <div class="skel-card" v-for="n in 3" :key="'mms-'+n" style="padding:14px"><span class="skel skel-line" style="width:40%"></span><span class="skel skel-line sm" style="width:88%"></span></div>
        </div>
        <div class="state-box" v-else-if="msgsError">
          <div class="state-title">{{ msgsError }}</div>
          <button class="state-btn" type="button" @click="loadMsgs(true)">重新加载</button>
        </div>
        <div class="state-box" v-else-if="!msgs.length">
          <div class="state-title">该频道暂无消息</div>
        </div>
        <div style="text-align:center" v-if="msgsHasMore">
          <button class="go" type="button" :disabled="msgsLoading" @click="moreMsgs">{{ msgsLoading ? '加载中…' : '加载更多' }}</button>
        </div>
      </div>

      <div class="mc-body mc-empty" v-else>
        <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M4 6h16v12H5.5L4 19.5V6z" stroke-linejoin="round"/></svg></span>
        <p style="font-weight:600;color:var(--tx);margin-top:6px">选择一个消息频道</p>
        <span>点击左侧列表即可阅读订单、优惠与客服通知详情</span>
      </div>
    </section>
  </div>
</div>`,
};
