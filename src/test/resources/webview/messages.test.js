window.runMessagesTests = function () {
  const results = [];
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const receive = (message) => window.chat.receive(message);
  const test = (name, run) => {
    try { run(); results.push({ name, passed: true }); }
    catch (error) { results.push({ name, passed: false, error: error.message }); }
  };
  const log = () => document.getElementById('log-content');
  const bar = () => document.getElementById('held-bar');
  const sent = (type) => window.__sent.filter((message) => message.type === type);
  window.__sent.length = 0;
  receive({ type: 'reset', items: [] });

  receive({ type: 'items', items: [{ id: 'u1', kind: 'user', text: 'rerun please', from: { id: 'c3', name: 'Payments' } }] });

  test('a message from another chat is labelled with its sender', () => {
    const msg = log().querySelector('.msg.user.from-chat');
    assert(msg, 'The message must be marked as from another chat');
    assert(msg.querySelector('.from').textContent.includes('Payments'), 'The label must name the sender');
    assert(!msg.textContent.includes('Message from Tether chat'), 'The header must not show');
  });

  test('the sender name selects its tab', () => {
    log().querySelector('.from button').click();
    assert(sent('showChat').some((m) => m.id === 'c3'), 'Clicking the name must ask for the sender tab');
  });

  receive({ type: 'items', items: [{ id: 't1', kind: 'tool', name: 'mcp__tether__send_message', input: { chat: 'Payments', text: 'hi' }, status: 'done', resultPreview: 'Queued for "Payments"; it\'ll run after its current turn.' }] });

  test('a sent message shows as a row naming its chat and outcome', () => {
    const row = log().querySelector('[data-id="t1"]');
    assert(row.textContent.includes('Message to Payments'), 'The row must name the chat');
    assert(row.textContent.includes('Queued'), 'The row must show the outcome');
  });

  test('a send row shows no outcome while it runs or when it failed', () => {
    receive({ type: 'items', items: [
      { id: 't2', kind: 'tool', name: 'mcp__tether__send_message', input: { chat: 'Payments', text: 'hi' }, status: 'running' },
      { id: 't3', kind: 'tool', name: 'mcp__tether__send_message', input: { chat: 'Payments', text: 'hi' }, status: 'done', resultPreview: 'Chat not found' },
    ] });
    assert(!log().querySelector('[data-id="t2"]').querySelector('.tool-outcome'), 'A running send must show no outcome');
    assert(!log().querySelector('[data-id="t3"]').querySelector('.tool-outcome'), 'An unknown result must show no outcome');
  });

  test('the held bar is hidden with nothing held', () => {
    receive({ type: 'held', items: [] });
    assert(bar().hidden, 'An empty held bar must be hidden');
  });

  receive({ type: 'held', items: [{ id: 'held-1', to: { id: 'c3', name: 'Payments' }, text: 'Can you rerun\nthe tests?' }] });

  test('a held message shows its chat, first line and buttons', () => {
    assert(!bar().hidden, 'The held bar must show');
    assert(bar().textContent.includes('Payments') && bar().textContent.includes('Can you rerun'), 'It must name the chat and quote the first line');
    assert(!bar().textContent.includes('the tests?'), 'Only the first line is quoted');
  });

  test('Send and Discard post their actions', () => {
    bar().querySelector('[data-action="heldSend"]').click();
    bar().querySelector('[data-action="heldDiscard"]').click();
    assert(sent('heldSend').some((m) => m.id === 'held-1'), 'Send must post heldSend');
    assert(sent('heldDiscard').some((m) => m.id === 'held-1'), 'Discard must post heldDiscard');
  });

  return results;
};
