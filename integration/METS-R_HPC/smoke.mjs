// Run against a fresh synchronized test run. This saves and reloads a snapshot
// and ends the simulation. Use Node 22+ (WebSocket is built in).
import assert from 'node:assert/strict';

const url = process.argv[2] || 'ws://127.0.0.1:52731';
const deadline = Date.now() + 240000;
const snapshot = {path: 'smoke-snapshot.zip'};
const timeout = setTimeout(() => { throw new Error('Simulator did not finish'); }, 300000);
let opened = false;
let done = false;
let stage = 'ready';
let advanced = false;
const signalId = 322; // NYC fixture. Query only this signal, not the entire city.
const advance = {commandId: 'smoke-advance', startTick: 3, tickCount: 2};

function connect() {
  const ws = new WebSocket(url);
  const send = (messageType, fields = {}) => ws.send(JSON.stringify({messageType, ...fields}));
  ws.onopen = () => { opened = true; };
  ws.onerror = () => {
    if (opened || Date.now() > deadline) throw new Error('WebSocket failed at ' + stage);
    setTimeout(connect, 1000);
  };
  ws.onclose = () => {
    if (opened && !done) throw new Error('Simulator closed during ' + stage);
    if (done) clearTimeout(timeout);
  };
  ws.onmessage = ({data}) => {
    const m = JSON.parse(data);
    console.log(stage, data.slice(0, 200));
    assert.equal(m.status, 'ok');
    if (m.messageType === 'step' && m.requestTick != null) return; // acknowledgement
    if (m.messageType === 'step' && !stage.startsWith('tick')) return; // heartbeat
    if (stage.startsWith('tick')) {
      assert.equal(m.messageType, 'step');
      if (m.tick !== Number(stage.slice(4))) return;
    } else {
      assert.equal(m.messageType, stage);
    }
    switch (stage) {
      case 'ready': stage = 'tick0'; break;
      case 'tick0': stage = 'capabilities'; send('capabilities'); break;
      case 'capabilities': stage = 'tick10'; send('step', {tick: 0, tickCount: 10}); break;
      case 'tick10': stage = 'save'; send('save', {data: snapshot}); break;
      case 'save': stage = 'tick12'; send('step', {tick: 10, tickCount: 2}); break;
      case 'tick12': stage = 'load'; send('load', {data: snapshot}); break;
      case 'load':
        assert.equal(m.tick, 10);
        stage = 'tick14';
        send('step', {tick: 10, tickCount: 4});
        break;
      case 'tick14': stage = 'reset'; send('reset'); break;
      case 'reset': assert.equal(m.tick, 0); stage = 'tick3'; send('step', {tick: 0, tickCount: 3}); break;
      case 'tick3':
        // Start green at tick 3. At tick 5 the scheduler should have applied
        // the change due at tick 4, even after a reset.
        stage = 'setSignalPhasePlanTicks';
        send(stage, {data: [{signalId, greenTicks: 1, yellowTicks: 5, redTicks: 9}]});
        break;
      case 'signal':
        assert.equal(m.data[0].state, 1);
        assert.equal(m.data[0].nextUpdateTime, 9);
        stage = 'end';
        send(stage);
        break;
      case 'setSignalPhasePlanTicks':
        assert.equal(m.data[0].nextUpdateTick, 4);
        stage = 'advanceAndSnapshot';
        send(stage, {data: advance});
        break;
      case 'advanceAndSnapshot':
        assert.equal(m.finalTick, 5);
        assert.equal(m.replayed, advanced);
        if (advanced) {
          stage = 'signal';
          send(stage, {data: [signalId]});
        } else {
          advanced = true;
          send(stage, {data: advance});
        }
        break;
      case 'end': done = true; ws.close(); break;
    }
  };
}

connect();
