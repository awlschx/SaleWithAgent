/* 前端 SSE 消费逻辑自检（Node，不依赖浏览器）：
 *   1) api.js 的 streamSupportMessage：字节分片、\r\n、心跳、映射、错误响应
 *   2) SupportView.dispatchMessage：meta/token/reset/persisted/done/error → 消息状态
 * 跑法：node scripts/test_frontend_sse.cjs
 */
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const JAVA_ROOT = path.resolve(__dirname, '../../src/main/resources/static/js');
const API_JS = path.join(JAVA_ROOT, 'api.js');
const VIEW_JS = path.join(JAVA_ROOT, 'components/SupportView.js');

function makeStreamCtx() {
  return {
    console, setTimeout, clearTimeout, TextEncoder, TextDecoder, URLSearchParams,
    AbortController, Date, JSON, Math, Number, String, Object, Array, Error, Set, Map, RegExp,
    sessionStorage: { getItem: () => 'test-token' },
    Auth: { onUnauthorized() {} },
    fetch: null,
  };
}

async function loadApi(fetchImpl) {
  const code = fs.readFileSync(API_JS, 'utf8');
  const ctx = makeStreamCtx();
  ctx.fetch = fetchImpl;
  ctx.globalThis = ctx;
  vm.createContext(ctx);
  vm.runInContext(code, ctx);
  return { API: vm.runInContext('API', ctx) };
}

function chunkedResponse(sseText, chunkSize) {
  const bytes = Buffer.from(sseText, 'utf8');
  const stream = new ReadableStream({
    start(controller) {
      for (let i = 0; i < bytes.length; i += chunkSize) {
        controller.enqueue(new Uint8Array(bytes.subarray(i, i + chunkSize)));
      }
      controller.close();
    },
  });
  return new Response(stream, { status: 200, headers: { 'content-type': 'text/event-stream' } });
}

async function testApiParser() {
  let captured = null;
  const sse = [
    ': ping\r\n\r\n',
    'event: meta\r\ndata: {"userMessage":{"id":9,"role":"user","content":"hi","createdAt":"2026-12-14T19:00:00"}}\r\n\r\n',
    'event: tool\ndata: {"name":"search_products"}\n\n',
    'event: token\ndata: {"text":"你"}\n\n',
    'event: token\ndata: {"text":"好"}\n\n',
    'event: persisted\ndata: {"reply":{"id":10,"role":"assistant","content":"你好","createdAt":"2026-12-14T19:00:01"}}\n\n',
    'event: done\ndata: {"content":"你好","status":"SENT"}\n\n',
  ].join('');
  const { API } = await loadApi(async (url, opts) => {
    captured = { url, opts };
    return chunkedResponse(sse, 7);     // 7 字节一片：会切在中文多字节中间、也会切在帧中间
  });

  const events = [];
  await API.streamSupportMessage('12', { content: 'hi', clientMessageId: 'c1', contentType: 'TEXT' },
    { onEvent: (name, data) => events.push([name, data]) });

  assert.strictEqual(captured.url, '/api/support/conversations/12/messages/stream');
  assert.strictEqual(captured.opts.method, 'POST');
  assert.strictEqual(captured.opts.headers.Authorization, 'Bearer test-token');
  assert.strictEqual(captured.opts.headers.Accept, 'text/event-stream');
  assert.deepStrictEqual(events.map(e => e[0]), ['meta', 'tool', 'token', 'token', 'persisted', 'done']);
  assert.strictEqual(events[0][1].userMessage.id, '9');
  assert.strictEqual(events[0][1].userMessage.senderType, 'USER');
  assert.ok(events[0][1].userMessage.createdAt > 0);
  assert.strictEqual(events[2][1].text + events[3][1].text, '你好');
  assert.strictEqual(events[4][1].reply.senderType, 'ASSISTANT');
  assert.strictEqual(events[4][1].reply.content, '你好');
  console.log('OK api.js streamSupportMessage：分片/CRLF/心跳/映射');

  const { API: API2 } = await loadApi(async () => new Response(JSON.stringify({ message: '未登录' }),
    { status: 401, headers: { 'content-type': 'application/json' } }));
  await assert.rejects(
    () => API2.streamSupportMessage('12', {}, {}),
    err => err.message === '未登录' && err.status === 401,
  );
  console.log('OK api.js 非 2xx 抛错');
}

function loadSupportView(apiImpl, toasts) {
  const code = fs.readFileSync(VIEW_JS, 'utf8');
  const ctx = {
    console, setTimeout, clearTimeout, Date, JSON, Math, Number, String, Object, Array, Error, Set, Map, RegExp,
    AbortController,
    Comps: {},
    API: apiImpl,
    toast: msg => toasts.push(msg),
  };
  ctx.globalThis = ctx;
  vm.createContext(ctx);
  vm.runInContext(code, ctx);
  return vm.runInContext('Comps.SupportView', ctx);
}

function makeThis(component) {
  const state = {
    demo: false,
    activeId: '1',
    stickToBottom: true,
    sendingById: {},
    conversations: [{ id: '1', lastMessage: '', updatedAt: 0 }],
    messagesById: { '1': [{
      id: 'local-c1', clientMessageId: 'c1', senderType: 'USER', contentType: 'TEXT',
      content: 'hi', createdAt: 1, status: 'SENDING',
    }] },
    $nextTick(cb) { if (cb) cb(); },
    scrollToLatest() {},
  };
  state.dispatchMessage = component.methods.dispatchMessage.bind(state);
  return state;
}

function mappedUser(extra = {}) {
  return { id: '9', clientMessageId: '', senderType: 'USER', contentType: 'TEXT', content: 'hi', createdAt: 123, status: 'SENT', ...extra };
}
function mappedReply(content, extra = {}) {
  return { id: '10', clientMessageId: '', senderType: 'AGENT', contentType: 'TEXT', content, createdAt: 456, status: 'SENT', ...extra };
}

async function testViewNormal() {
  const toasts = [];
  const comp = loadSupportView({
    async streamSupportMessage(id, payload, { onEvent }) {
      onEvent('meta', { userMessage: mappedUser() });
      onEvent('tool', { name: 'search_products' });
      onEvent('token', { text: '你' });
      onEvent('token', { text: '好' });
      onEvent('persisted', { reply: mappedReply('你好') });
      onEvent('done', { content: '你好', status: 'SENT' });
    },
  }, toasts);
  const st = makeThis(comp);
  await st.dispatchMessage('1', st.messagesById['1'][0]);
  const rows = st.messagesById['1'];
  assert.strictEqual(rows.length, 2);
  assert.strictEqual(rows[0].id, '9');
  assert.strictEqual(rows[0].status, 'SENT');
  assert.strictEqual(rows[0].clientMessageId, 'c1');
  assert.strictEqual(rows[1].id, '10');
  assert.strictEqual(rows[1].content, '你好');
  assert.ok(!rows[1].streaming);
  assert.strictEqual(st.conversations[0].lastMessage, '你好');
  assert.strictEqual(st.sendingById['1'], false);
  assert.deepStrictEqual(toasts, []);
  console.log('OK SupportView 正常流：meta 替换用户消息 / token 拼接 / persisted 替换占位');
}

async function testViewResetAndError() {
  const toasts = [];
  const comp = loadSupportView({
    async streamSupportMessage(id, payload, { onEvent }) {
      onEvent('meta', { userMessage: mappedUser() });
      onEvent('token', { text: '编造内容' });
      onEvent('reset', { reason: 'fabricated_no_tool' });
      onEvent('persisted', { reply: mappedReply('商品检索暂时异常，请稍后再试。', { id: '11', status: 'FAILED' }) });
      onEvent('done', { content: '商品检索暂时异常，请稍后再试。', status: 'FAILED' });
    },
  }, toasts);
  const st = makeThis(comp);
  await st.dispatchMessage('1', st.messagesById['1'][0]);
  const rows = st.messagesById['1'];
  assert.strictEqual(rows.length, 2);
  assert.strictEqual(rows[1].content, '商品检索暂时异常，请稍后再试。');
  assert.ok(!rows[1].streaming);
  console.log('OK SupportView reset 清空 → persisted 兜底文案');

  const toasts2 = [];
  const comp2 = loadSupportView({
    async streamSupportMessage() {
      throw new Error('网络断了');
    },
  }, toasts2);
  const st2 = makeThis(comp2);
  await st2.dispatchMessage('1', st2.messagesById['1'][0]);
  const rows2 = st2.messagesById['1'];
  assert.strictEqual(rows2.length, 1);
  assert.strictEqual(rows2[0].status, 'FAILED');
  assert.deepStrictEqual(toasts2, ['网络断了']);
  console.log('OK SupportView meta 前失败：用户消息 FAILED + toast');

  /* 已收到 meta 后断流，可通过原消息标识取回结果。 */
  const toasts3 = [];
  const comp3 = loadSupportView({
    async streamSupportMessage(id, payload, { onEvent }) {
      onEvent('meta', { userMessage: mappedUser() });
      onEvent('token', { text: '半截' });
      throw new Error('流中断');
    },
  }, toasts3);
  const st3 = makeThis(comp3);
  await st3.dispatchMessage('1', st3.messagesById['1'][0]);
  const rows3 = st3.messagesById['1'];
  assert.strictEqual(rows3.length, 2);
  assert.strictEqual(rows3[0].status, 'AWAITING_REPLY');
  assert.strictEqual(rows3[1].content, '半截');
  assert.ok(!rows3[1].streaming);
  console.log('OK SupportView meta 后断流：保留已展示内容并收尾');
}

async function testVerifiedAnswerProgress() {
  let state;
  const comp = loadSupportView({
    async streamSupportMessage(id, payload, { onEvent }) {
      onEvent('meta', { userMessage: mappedUser() });
      onEvent('start', {});
      const placeholder = () => state.messagesById['1'][1];
      assert.strictEqual(placeholder().streamingStatus, '正在思考…');
      for (const [name, hint] of [
        ['list_my_orders', '正在查询订单…'],
        ['preview_order', '正在核算订单金额…'],
        ['precheck_after_sale', '正在核对售后资格…'],
        ['write:order_cancel', '正在处理操作…'],
      ]) {
        onEvent('tool', { name });
        assert.strictEqual(placeholder().streamingStatus, hint);
        assert.strictEqual(placeholder().content, '');
      }
      onEvent('progress', { stage: 'verifying' });
      assert.strictEqual(placeholder().streamingStatus, '正在核对回复…');
      assert.strictEqual(placeholder().content, '');
      // Java 落库回执缺失时，也能通过 done 展示通过校验的正文。
      onEvent('done', { content: '订单金额为199元。', status: 'SENT' });
      assert.strictEqual(placeholder().content, '订单金额为199元。');
      assert.strictEqual(placeholder().streaming, false);
    },
  }, []);
  state = makeThis(comp);
  await state.dispatchMessage('1', state.messagesById['1'][0]);
  assert.strictEqual(state.messagesById['1'].length, 2);
  console.log('OK 查询、售后与操作进度实时展示，正文仅在 done 后展示');
}

async function testRetryReplaysOneReply() {
  const keys = [];
  const comp = loadSupportView({
    async streamSupportMessage(id, payload, { onEvent }) {
      keys.push(payload.clientMessageId);
      onEvent('meta', { userMessage: mappedUser() });
      if (keys.length === 1) {
        onEvent('token', { text: '半截' });
        throw new Error('连接中断');
      }
      if (keys.length === 2) {
        onEvent('done', { status: 'AWAITING_REPLY' });
        return;
      }
      onEvent('persisted', { reply: mappedReply('完整回复') });
      onEvent('done', { status: 'SENT', content: '完整回复' });
    },
  }, []);
  const state = makeThis(comp);
  const rows = state.messagesById['1'];
  await state.dispatchMessage('1', rows[0]);
  await comp.methods.retry.call(state, rows[0]);
  assert.strictEqual(rows[0].status, 'AWAITING_REPLY');
  await comp.methods.retry.call(state, rows[0]);
  assert.deepStrictEqual(keys, ['c1', 'c1', 'c1']);
  assert.deepStrictEqual(rows.map(m => m.id), ['9', '10']);
  assert.strictEqual(rows[1].content, '完整回复');
  assert.strictEqual(rows[0].status, 'SENT');
}

async function testCreateConversation() {
  const conversations = [{ id: '1' }];
  const component = loadSupportView({
    async createSupportConversation() {
      const id = String(conversations.length + 1);
      conversations.unshift({ id });
      return id;
    },
    async getSupportConversations() { return { items: [...conversations] }; },
  }, []);
  const state = Object.assign(component.data(), component.methods, { async selectConversation() {} });
  await state.loadConversations();
  assert.strictEqual(state.activeId, '1');
  await Promise.all([state.createConversation(), state.createConversation()]);
  assert.strictEqual(conversations.length, 2);
  assert.strictEqual(state.activeId, '2');
  for (let i = 0; i < 7; i++) await state.createConversation();
  assert.strictEqual(conversations.length, 8);
  assert.strictEqual(state.activeId, '8');
}

(async () => {
  await testCreateConversation();
  await testRetryReplaysOneReply();
  await testVerifiedAnswerProgress();
  await testApiParser();
  await testViewNormal();
  await testViewResetAndError();
  console.log('前端 SSE 自检全部通过');
})().catch(err => { console.error(err); process.exit(1); });
