// Embedded host. Media and signaling stay in Android. Only frame metadata and
// validated desktop commands cross this boundary. All messages are JSON values.
const pending = new Map(), alarms = new Map();
let serial = 0, stream, session, picture;
function setTimeout(callback, ms) {
  const id = ++serial;
  alarms.set(id, callback);
  alarm(id, ms);
  return {id, unref() {}};
}
function clearTimeout(timer) {
  if (timer && alarms.delete(timer.id)) cancelAlarm(timer.id);
}
class AbortController {
  signal = {aborted:false};
  abort() {
    this.signal.aborted = true;
    this.signal.cancel?.();
  }
}
const timers = {setTimeout(ms, _, {signal}) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(resolve, ms);
    signal.cancel = () => { clearTimeout(timer); reject(Error('Cancelled')); };
  });
}};
const Buffer = {byteLength: utf8Size};
const console = {error() {}};
// Send only fixed local categories. Never forward a remote message or command body.
function finish(error, origin) {
  let cause = origin ?? 'FINISHED';
  if (error) {
    const message = error.message;
    cause = 'FAILED';
    const failure = [
      'Invalid Skydive JSON','Invalid Skydive event','Invalid Skydive input receipt',
      'Invalid frame','A frame is already pending','Display geometry changed','Frame sequence exhausted',
      'Invalid event identifier','Invalid command update','Invalid command batch','Invalid ink preview',
      'Unexpected typing preview','Oversized typing command','Command already ended',
      'Missing or conflicting command','Too many pending command updates','Command delivery paused',
      'A command is already pending','Stale picture','Out-of-order command','Stream closed',
      'Skydive session mismatch','Skydive answer required','Skydive instruction not accepted',
      'Invalid Skydive call ID','Invalid Skydive answer'
    ].indexOf(message);
    if (failure !== -1) noteContext('FAULT', failure+1);
    if (message === 'Skydive peer disconnected') {
      traceGesture('recovery timeout');
      cause = 'RECOVERY_TIMEOUT';
    } else if (message === 'Skydive input handshake timed out') cause = 'HANDSHAKE_TIMEOUT';
    else if (message === 'Safety check did not allow execution') cause = error.safety ?? 'SAFETY_STOP';
    else if (message === 'Memory unconfirmed') cause = 'MEMORY_UNCONFIRMED';
    else if (message === 'Memory conflict') cause = 'MEMORY_CONFLICT';
    else if (message === 'Memory backlog') cause = 'MEMORY_BACKLOG';
    else if (message === 'Memory storage') cause = 'MEMORY_STORAGE';
    else if (message === 'History transfer timeout') cause = 'MEMORY_TIMEOUT';
    else if (message === 'Memory archive') cause = 'MEMORY_ARCHIVE';
    else if (message === 'Memory incomplete' || message === 'Memory malformed') cause = 'MEMORY_INVALID';
    else if (message === 'Unexpected Skydive closure') cause = 'UNEXPECTED_CLOSE';
    else if (message === 'Command session limit reached') cause = 'COMMAND_LIMIT';
    else if (message?.startsWith('Skydive service error')) cause = 'SERVICE_ERROR';
    else if (message === 'Unsupported Skydive event') cause = 'UNSUPPORTED_EVENT';
    if (cause === 'FAILED' && failure === -1) noteContext('FAULT',0);
  }
  endCall(Boolean(error), error?.code === 'SKYDIVE_ACCESS', cause);
}
function call(_, {method, params}) {
  if (method === 'skydive_frame') return Promise.resolve(picture);
  if (method === 'skydive_key_frame' || method === 'skydive_stop') return Promise.resolve(true);
  if (method === 'skydive_open') return Promise.resolve({
    app:'phone', stream_id:randomUUID(), cursor:true, foreground:true, live_voice:voice, ink, inset, pairTaps, rapidInput,
  });
  const id = ++serial;
  return new Promise(resolve => {
    pending.set(id, resolve);
    dispatch(id, method, JSON.stringify(params));
  });
}
function saveMemory(data) {
  const id = ++serial;
  return new Promise((resolve, reject) => {
    pending.set(id, resolve);
    try {
      if (commitMemory(data, id) !== true) throw Error('Memory storage');
    } catch (e) {
      pending.delete(id);
      reject(e);
    }
  });
}
let voice, ink, inset, pairTaps, rapidInput, frameConfirmed = false;
async function start(config) {
  inset = config.inset === true;
  pairTaps = config.pairTaps === true;
  ink = config.ink === true;
  voice = config.task === '';
  rapidInput = voice && config.rapidInput === true;
  stream = await openSkydive('phone', call, undefined, {sessionId:randomUUID()}, finish);
  session = typedSession({
    voice, saveMemory, newCallNote:config.newCallNote, pageCount:config.pageCount, trialChunks:config.trialChunks, memory:config.memory, probe:config.probe === true, instruction:voice ? undefined : config.task,
    send:event => sendMessage(JSON.stringify(event)), ready:activate, close:finish,
    redirect:stream.redirect, linkChanged:() => stream.redirect({forgetPictures:true}),
    commands:stream.receive, onLabel:stream.announce,
  });
  session.answer({session:{id:config.id},transport:{type:'webrtc',sdp:'native'}});
}
async function receiveNative({type, value, id}) {
  if (type === 'start') return start(value);
  if (type === 'link') return session.connection(value);
  if (type === 'historyDrained') return session.historyDrained();
  if (type === 'alarm') {
    const fn = alarms.get(id);
    alarms.delete(id);
    fn?.();
  } else if (type === 'reply') {
    const resolve = pending.get(id);
    pending.delete(id);
    resolve?.(value);
  } else if (type === 'frame') {
    picture = {...value, mimeType:'video/avc',data:true};
    await stream.next({video:true});
    if (!frameConfirmed) { frameConfirmed = true; noteContext('FRAME_OK'); }
  } else if (type === 'event') {
    await session.receive(value);
  } else if (type === 'interrupt') stream?.redirect({forgetPictures:true});
}
globalThis.pump = () => { receiveNative(JSON.parse(takeMessage())).catch(finish); };
