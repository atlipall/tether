window.runCopyTests = async function () {
  const results = [];
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const test = async (name, run) => {
    try { await run(); results.push({ name, passed: true }); }
    catch (error) { results.push({ name, passed: false, error: error.message }); }
  };
  const receive = (message) => window.chat.receive(message);
  const sent = (type) => window.__sent.filter((message) => message.type === type);
  const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  const log = () => document.getElementById('log-content');
  const status = () => document.getElementById('copy-status').textContent;
  const reply = 'Use this prompt:\n\n```\nBuild a model.\n\n- Subagent 1\n```\n\nThen **apply** it.';
  const copyReply = () => log().querySelector('.result .copy-reply');
  const codeCopy = () => log().querySelector('.code-block > button.copy');
  const answerLastCopy = (ok) => receive({ type: 'copied', reqId: sent('copy').at(-1).reqId, ok });

  window.__sent.length = 0;
  receive({ type: 'reset', items: [] });
  receive({ type: 'items', items: [
    { id: 'u1', kind: 'user', text: 'give me a prompt' },
    { id: 'a0', kind: 'assistant', text: 'Let me look first.' },
    { id: 'a1', kind: 'assistant', text: reply, streaming: true },
  ] });

  await test('a streaming reply offers no copy until it is finished', async () => {
    assert(!codeCopy(), 'A streaming reply must not offer Copy');
  });

  receive({ type: 'item', item: { id: 'a1', kind: 'assistant', text: reply } });

  await test('a finished message reserves no space for a copy button of its own', async () => {
    assert(!log().querySelector('.msg.assistant > button, .msg-actions'), 'Messages must not carry their own copy row');
  });

  await test('a code block copies its own text once the IDE confirms', async () => {
    window.__sent.length = 0;
    codeCopy().click();
    assert(sent('copy').length === 1, 'Copy must reach the IDE once');
    assert(sent('copy')[0].text === 'Build a model.\n\n- Subagent 1', 'Copy must send the block text, got ' + JSON.stringify(sent('copy')[0].text));
    assert(sent('copy')[0].html === undefined, 'A code block is copied as plain text');
    assert(!codeCopy().classList.contains('copied'), 'Nothing shows as copied before the IDE says so');
    answerLastCopy(true);
    assert(codeCopy().classList.contains('copied') && codeCopy().getAttribute('aria-label') === 'Copied', 'The button must show it copied');
    await wait(50);
    assert(status() === 'Copied', 'Screen readers must hear Copied');
  });

  receive({ type: 'item', item: { id: 'r1', kind: 'result', durationMs: 20300 } });

  await test('the result line copies the turn\'s last reply as markdown with an html form', async () => {
    assert(copyReply() && copyReply().textContent === 'Copy reply', 'A finished turn with a reply must offer Copy reply');
    assert(/^Done · 20\.3s · Copy reply$/.test(log().querySelector('.result-line').textContent), 'Copy reply goes at the end of the result line');
    window.__sent.length = 0;
    copyReply().click();
    const copy = sent('copy')[0];
    assert(copy && copy.text === reply, 'The reply must copy as its markdown, not an earlier message');
    assert(/<strong>apply<\/strong>/.test(copy.html) && /<pre><code>/.test(copy.html), 'The html form must carry the formatting');
    assert(!/code-block|button/.test(copy.html), 'The html form must not carry the page\'s own controls');
  });

  await test('a copy the IDE refuses says so, then goes back', async () => {
    answerLastCopy(false);
    assert(copyReply().classList.contains('copy-failed') && /Couldn.t copy/.test(copyReply().textContent), 'A refused copy must say it could not copy');
    await wait(50);
    assert(/Couldn.t copy/.test(status()), 'Screen readers must hear the failure');
    await wait(1550);
    assert(!copyReply().classList.contains('copy-failed') && copyReply().textContent === 'Copy reply', 'The link must go back to Copy reply');
  });

  await test('a turn without a reply offers no Copy reply', async () => {
    receive({ type: 'items', items: [
      { id: 'u2', kind: 'user', text: 'run it' },
      { id: 'r2', kind: 'result', durationMs: 1000 },
    ] });
    const last = [...log().querySelectorAll('.result')].at(-1);
    assert(!last.querySelector('.copy-reply'), 'A turn whose reply came before its prompt must not copy it');
  });

  return results;
};
