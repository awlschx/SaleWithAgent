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
    typeText(t) { return ({ ORDER: '订单', COUPON: '优惠券', SUPPORT: '客服', SYSTEM: '系统' })[t] || '系统'; },
    async loadUnread() {
      try { this.unread = num((await API.getUnreadCount())?.count); } catch (e) { /* 未读数拿不到不影响列表 */ }
    },
    /* -------- 左：发消息人 -------- */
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
        this.threadsError = e.message || '发消息人列表加载失败';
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
    /* -------- 右：该人的消息 -------- */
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
        this.msgsError = e.message || '消息加载失败';
      } finally {
        this.msgsLoading = false;
      }
    },
    moreMsgs() { this.msgsPage += 1; this.loadMsgs(false); },
    /* 点一条消息：标已读 + 按 linkType 跳转 */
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
  <div class="crumb"><a @click="go('#/')">首页</a> / 消息中心</div>

  <div class="mc-wrap">
    <!-- 左：3，发消息的人 -->
    <aside class="mc-col">
      <div class="mc-hd"><h3>消息</h3><small v-if="unread">{{ unread }} 条未读</small><small v-else>暂无未读</small></div>
      <div class="mc-list" @scroll="onThreadsScroll">
        <div class="mc-thread" v-for="t in threads" :key="t.id" :class="{on:t.id===activeId}" @click="open(t.id)">
          <span class="mc-av" :class="t.type.toLowerCase()">{{ (t.name || '系')[0] }}</span>
          <span class="mc-thread-main">
            <span class="mc-thread-top"><b>{{ t.name }}</b><i>{{ t.updatedAt ? day(t.updatedAt) : '' }}</i></span>
            <span class="mc-thread-last">{{ t.lastMessage || '暂无消息' }}</span>
          </span>
          <em class="mc-badge" v-if="t.unread">{{ t.unread > 99 ? '99+' : t.unread }}</em>
        </div>

        <div class="empty" v-if="threadsLoading && !threads.length">正在加载…</div>
        <div class="empty" v-else-if="threadsError">{{ threadsError }}<a @click="loadThreads(true)">重试</a></div>
        <div class="empty" v-else-if="!threads.length">还没有收到消息</div>
      </div>
    </aside>

    <!-- 右：7，消息内容 -->
    <section class="mc-col">
      <div class="mc-hd">
        <h3 v-if="cur">{{ cur.name }}<em class="mc-tag">{{ typeText(cur.type) }}</em></h3>
        <h3 v-else>消息详情</h3>
        <small>{{ cur ? typeText(cur.type) : '从左侧选择发消息的人' }}</small>
      </div>

      <div class="mc-body" v-if="cur">
        <div class="mc-msg" v-for="m in msgs" :key="m.id" :class="{unread:!m.read}" @click="openMsg(m)">
          <div class="mc-msg-top"><b>{{ m.title || '通知' }}</b><i>{{ m.at ? fmtTime(m.at).slice(5,16) : '' }}</i></div>
          <div class="mc-msg-text">{{ m.content }}</div>
          <a class="rvlink" v-if="m.linkType">查看详情</a>
        </div>

        <div class="empty" v-if="msgsLoading && !msgs.length">正在加载…</div>
        <div class="empty" v-else-if="msgsError">{{ msgsError }}<a @click="loadMsgs(true)">重试</a></div>
        <div class="empty" v-else-if="!msgs.length">这个人还没有给你发消息</div>
        <div style="text-align:center" v-if="msgsHasMore">
          <button class="go" :disabled="msgsLoading" @click="moreMsgs">{{ msgsLoading ? '加载中…' : '加载更多' }}</button>
        </div>
      </div>

      <div class="mc-body mc-empty" v-else>
        <p>从左侧选择发消息的人</p>
        <span>消息内容会显示在这里</span>
      </div>
    </section>
  </div>
</div>`,
};
