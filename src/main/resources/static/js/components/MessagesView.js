/* 消息中心。手机先显示发件列表，进入频道后再读消息。 */
Comps.MessagesView = {
  data() {
    return {
      threads: [], threadsLoading: false, threadsError: '', threadsPage: 0, threadsHasMore: false,
      activeId: '', msgs: [], msgsLoading: false, msgsError: '', msgsPage: 0, msgsHasMore: false,
      unread: null, unreadRequest: 0, messageRequest: 0,
    };
  },
  computed: {
    cur() { return this.threads.find(t => t.id === this.activeId) || null; },
    guest() { return !Store.user && !Store.token; },
  },
  mounted() { if (!this.guest) this.loadThreads(true); },
  methods: {
    uniq(list) {
      const seen = new Set();
      return list.filter(x => (seen.has(x.id) ? false : (seen.add(x.id), true)));
    },
    icon(type) { return ({ ORDER: 'box', COUPON: 'ticket', SUPPORT: 'message' })[type] || 'bell'; },
    destination(m) {
      if (m.linkType === 'PRODUCT' && m.linkTarget) return '查看商品';
      return ({ SUPPORT: '联系客服', ORDER: '查看订单', COUPON: '查看优惠券' })[m.linkType] || '';
    },
    async loadUnread() {
      const request = ++this.unreadRequest;
      try {
        const res = await API.getUnreadCount();
        if (request !== this.unreadRequest) return;
        const count = Number(res?.count ?? res);
        this.unread = Number.isFinite(count) ? count : null;
      } catch (e) {
        if (request === this.unreadRequest) this.unread = null;
      }
    },
    async loadThreads(reset) {
      if (this.threadsLoading) return;
      const page = reset ? 1 : this.threadsPage + 1;
      this.threadsError = '';
      this.threadsLoading = true;
      try {
        const res = await API.getMessageThreads({ page, size: 20 });
        this.threads = reset ? res.items : this.uniq([...this.threads, ...res.items]);
        this.threadsPage = page;
        this.threadsHasMore = res.hasMore && res.items.length > 0;
        if (reset) {
          this.loadUnread();
          const current = this.cur || (!matchMedia('(max-width: 760px)').matches && this.threads[0]);
          if (current) this.open(current.id);
          else this.back();
        }
      } catch (e) {
        this.threadsError = '消息列表暂时无法加载';
      } finally {
        this.threadsLoading = false;
      }
    },
    onThreadsScroll(e) {
      const el = e.target;
      if (el.scrollTop + el.clientHeight >= el.scrollHeight - 24 && this.threadsHasMore && !this.threadsError) {
        this.loadThreads(false);
      }
    },
    back() {
      ++this.messageRequest;
      this.activeId = '';
      this.msgsLoading = false;
    },
    open(id) {
      this.activeId = id;
      this.msgs = [];
      this.msgsHasMore = false;
      this.loadMsgs(true);
    },
    async loadMsgs(reset) {
      if (!this.activeId || (!reset && this.msgsLoading)) return;
      const request = ++this.messageRequest;
      const thread = this.cur;
      const page = reset ? 1 : this.msgsPage + 1;
      this.msgsError = '';
      this.msgsLoading = true;
      try {
        const res = await API.getThreadMessages(this.activeId, { page, size: 20 });
        if (request !== this.messageRequest) return;
        this.msgs = reset ? res.items : this.uniq([...this.msgs, ...res.items]);
        this.msgsPage = page;
        this.msgsHasMore = res.hasMore && res.items.length > 0;
        if (reset && thread?.unread) this.markThreadRead(thread);
      } catch (e) {
        if (request === this.messageRequest) this.msgsError = '消息内容暂时无法加载';
      } finally {
        if (request === this.messageRequest) this.msgsLoading = false;
      }
    },
    async markThreadRead(thread) {
      try {
        await API.markThreadRead(thread.id);
        thread.unread = 0;
        if (this.activeId === thread.id) this.msgs.forEach(m => { m.read = true; });
        this.loadUnread();
      } catch (e) { toast('未能同步已读状态'); }
    },
    openMsg(m) {
      if (!m.read) {
        const thread = this.cur;
        API.markMessageRead(m.id).then(() => {
          m.read = true;
          if (thread?.unread) thread.unread--;
          this.loadUnread();
        }).catch(() => toast('未能同步已读状态'));
      }
      switch (m.linkType) {
        case 'SUPPORT': return go('#/support');
        case 'ORDER': return go('#/me/orders');
        case 'COUPON': return go('#/me/coupons');
        case 'PRODUCT': if (m.linkTarget) go('#/item/' + encodeURIComponent(m.linkTarget));
      }
    },
  },
  template: `<div class="w svc svc-inbox">
    <section v-if="guest || (!threads.length && !threadsLoading)" class="svc-guest">
      <span class="svc-portrait"><s-icon name="bell"/></span>
      <p class="svc-caption">消息中心</p>
      <h1>{{ guest ? '登录后查看消息' : threadsError || '暂时没有新消息' }}</h1>
      <p>{{ guest ? '在这里查看订单动态、优惠与客服提醒。' : threadsError ? '可以稍后重试，或直接前往订单页查询进度。' : '新的订单动态、优惠与客服提醒会显示在这里。' }}</p>
      <div class="svc-links" :class="{'svc-recovery': !guest}">
        <a v-if="guest" class="svc-primary" href="#/login/messages">登录查看 <s-icon name="next"/></a>
        <button v-else class="svc-primary" type="button" @click="loadThreads(true)"><s-icon name="refresh"/>{{ threadsError ? '重新加载' : '刷新消息' }}</button>
        <a class="svc-secondary" v-if="!guest" href="#/me/orders">我的订单</a>
        <a class="svc-secondary" href="#/support">联系客服</a>
      </div>
    </section>
    <div v-else class="svc-frame" :class="{ 'has-thread': !!cur }">
      <aside class="svc-side" aria-label="发件列表">
        <div class="svc-side-head">
          <h1>消息中心 <small v-if="unread!=null">{{ unread ? unread+' 条未读' : '全部已读' }}</small></h1>
          <button class="svc-icon" type="button" aria-label="刷新消息" title="刷新消息" @click="loadThreads(true)" :disabled="threadsLoading">
            <s-icon name="refresh" :class="{ 'svc-spin': threadsLoading }"/>
          </button>
        </div>
        <nav class="svc-list" @scroll="onThreadsScroll" aria-label="消息频道">
          <button class="svc-thread" type="button" v-for="t in threads" :key="t.id" :class="{'is-active':t.id===activeId}" :aria-current="t.id===activeId ? 'page' : undefined" @click="open(t.id)">
            <span class="svc-symbol"><s-icon :name="icon(t.type)"/><b v-if="t.unread">{{ t.unread > 99 ? '99+' : t.unread }}</b></span>
            <span class="svc-preview">
              <span><strong>{{ t.name }}</strong><time>{{ t.updatedAt ? day(t.updatedAt).slice(5) : '' }}</time></span>
              <small>{{ t.lastMessage || '暂无消息' }}</small>
            </span>
          </button>
          <div v-if="threadsLoading && !threads.length" class="svc-placeholder" aria-label="正在加载消息">
            <span v-for="n in 3" :key="n" class="skel"></span>
          </div>
          <div v-else-if="threadsError" class="svc-side-note">
            <p>{{ threadsError }}</p>
            <button class="svc-more" type="button" @click="loadThreads(true)">重试</button>
          </div>
          <button v-else-if="threadsHasMore" class="svc-more" type="button" :disabled="threadsLoading" @click="loadThreads(false)">{{ threadsLoading ? '加载中…' : '更多频道' }}</button>
        </nav>
        <div class="svc-side-links"><a href="#/support"><s-icon name="message"/>联系客服</a></div>
      </aside>
      <section class="svc-dialog">
        <header class="svc-head">
          <button type="button" class="svc-icon svc-mobile" @click="back" aria-label="返回消息列表"><s-icon name="back"/></button>
          <h2>{{ cur?.name || '消息详情' }}</h2>
        </header>
        <div v-if="cur" class="svc-notices" :key="activeId">
          <button v-for="m in msgs" :key="m.id" type="button" class="svc-notice" :class="{ 'is-unread':!m.read }" :disabled="m.read && !destination(m)" @click="openMsg(m)">
            <span class="svc-subject"><strong>{{ m.title || '通知' }}</strong><time>{{ m.at ? fmtTime(m.at) : '' }}</time></span>
            <span class="svc-text">{{ m.content }}</span>
            <span class="svc-ink" v-if="destination(m)">{{ destination(m) }}<s-icon name="next"/></span>
          </button>
          <div v-if="msgsLoading && !msgs.length" class="svc-placeholder" aria-label="正在加载消息内容">
            <span v-for="n in 3" :key="n" class="skel"></span>
          </div>
          <div class="svc-state" v-else-if="msgsError">
            <p>{{ msgsError }}</p>
            <button class="svc-secondary" type="button" @click="loadMsgs(!msgs.length)">重试</button>
          </div>
          <div class="svc-state" v-else-if="!msgs.length">该频道暂无消息</div>
          <button class="svc-more" type="button" v-else-if="msgsHasMore" :disabled="msgsLoading" @click="loadMsgs(false)">{{ msgsLoading ? '加载中…' : '加载更多' }}</button>
        </div>
        <div v-else class="svc-state"><s-icon name="bell"/>选择一个频道查看消息</div>
      </section>
    </div>
  </div>`,
};
