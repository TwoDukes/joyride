// Typed, fresh-session subset of SkydiveTransceiver. No account, network,
// history, microphone or device access here. A session ID binds two replies
// from the same peer. It does not authenticate the signaling service.
import {noteContext} from './commands.mjs';
import {randomUUID} from 'node:crypto';
import timing from './timing.json' with {type:'json'};

export const channelOptions = Object.freeze({negotiated:true, id:0});

function identifier(value, kind) {
  if (typeof value !== 'string' || !value.trim() || value.length > 256) throw Error('Invalid Skydive ' + kind + ' ID');
  return value;
}

export function offerBody({type, sdp}) {
  if (type !== 'offer' || typeof sdp !== 'string' || !sdp) throw Error('Invalid Skydive offer');
  // Local peers see this offer. For authenticated calls the kernel takes
  // only the SDP and constructs its own session.
  // TODO: Match ANDROID when SkydiveSignaling retires PROTOTYPE_PLATFORM.
  return {session:{type:'skydive', computer:{platform:'macos'}},
    transport:{type:'webrtc', dcid:channelOptions.id, sdp}};
}

function validate(instruction) {
  if (typeof instruction !== 'string' || !instruction.trim() || instruction.length > 8192)
    throw Error('A typed Skydive instruction is required');
}

// A startup error can contain arbitrary text, including the offer. Report
// only recognized categories and names of fields this client constructs.
function serviceError(event, beforeCreation) {
  const {code, message} = event.error ?? event;
  // Never copy free text, values, unknown field names, or request identifiers.
  const fields = [event.error?.param, event.error?.field, event.param, event.field,
    event.error?.type, code, message, event.error].filter(v => typeof v === 'string')
    .map(v => v.toLowerCase().split(/[^a-z0-9]+/).filter(Boolean));
  const known = ['history', 'state snapshot', 'state revision', 'retention days', 'remaining items',
    'resume','next task id','deferred tasks','deferred files','visible count','submission ids',
    'wire bytes','last update id','ids','tasks','files','items',
    'id','kind','created','expires at','task ids','attachments','ciphertext','text','sequence',
    'item sequence','last item sequence','payload','bytes','size','length','page index','origin revision',
    'checkpoint','version','memory','snapshot','revision','model','platform','input','audio','video','transport'];
  const kinds = ['unsupported','unknown','unexpected','invalid','missing','required','forbidden',
    'unrecognized','not allowed','not enabled','unavailable','quota','rate limit','server error',
    'empty','expected','positive','minimum','not permitted','extra','maximum','too long',
    'too large','exceeds','exceeded','limit','integer','array','string','object','format','duplicate','order'];
  // Match phrases within one value only. Consume a matched compound before
  // checking individual words, so deferred_tasks does not also report tasks.
  function reportTerms(words, prefix, limit) {
    const allowed = new Set(words);
    const found = new Set();
    for (const tokens of fields) {
      for (let i=0; i<tokens.length && found.size<limit; i++) {
        for (let n=Math.min(3,tokens.length-i); n>0; n--) {
          const name=tokens.slice(i,i+n).join(' ');
          if (!allowed.has(name)) continue;
          found.add(name);
          i+=n-1;
          break;
        }
      }
    }
    for (const name of found) noteContext(prefix+name.replace(/ /g,'_').toUpperCase());
  }
  reportTerms(known,'FIELD_',6);
  reportTerms(kinds,'ISSUE_',4);
  const reason = [code, message, event.error].filter(v => typeof v === 'string').join(' ').toLowerCase();
  const terms = reason.split(/[^a-z]+/);
  const categories = [
    'access','denied','forbidden','unauthorized','entitlement','authentication','quota','limit',
    'platform','macos','android','keyboard','keys','drawing','previews','reasoning','extensions',
    'timing','monotonic','freshness','model','context','input','audio','video','transport','computer',
    'session','unsupported','invalid','missing','required','unknown','expected','allowed','unavailable',
    'command','status','result','results','interrupted','cancelled','failed','code','timestamp','error','value',
  ].filter(name => terms.includes(name));
  const error = Error('Skydive service error' + (categories.length ? ' (' + categories.join(',') + ')' : ''));
  // Only a refusal before session.created guarantees that neither text
  // nor a frame could have reached the peer.
  if (beforeCreation && categories.includes('platform')) error.code = 'SKYDIVE_PLATFORM';
  else if (beforeCreation && /\b(entitlement|forbidden|not entitled|access denied|permission denied|no access|not have access|(?:don|doesn) t have access|skydive access required|skydive (is )?not enabled)\b/.test(terms.join(' ')))
    error.code = 'SKYDIVE_ACCESS';
  return error;
}

export function typedSession({instruction, newCallNote, voice = false, send, ready, close, commands, redirect, linkChanged, onStage, onLabel, saveMemory, pageCount = 0, trialChunks, memory, probe = false}) {
  if (!voice) validate(instruction);
  else if (instruction !== undefined) throw Error('Voice requires an empty initial instruction');
  if (newCallNote !== undefined) {
    if (!voice || !memory || probe || memory.resume !== false) throw Error('Invalid new call mode');
    validate(newCallNote);
  }
  let waitingModel;
  let id, receipt, active = false, ended = false, disconnected = false;
  // Each result has its own client event ID. Its acknowledgement
  // must never satisfy a text submission, even while steering.
  const results = new Set();
  let partial = false, sawTelemetry = false, sawTotals = false;
  let lastWindow, lastRevision;
  let waitingForPage = false, trialTimer, pageRequests = 0;
  // Only Android can bind a frozen archive. Requests can select a page
  // of that archive, never another session, path, key or revision.
  const paged = Number.isSafeInteger(pageCount) && pageCount > 0 && pageCount <= 65536 &&
    memory?.resume === false && Number.isSafeInteger(memory.remaining_items) &&
    memory.remaining_items >= pageCount;
  let nextPage = 0, binaryStarted = false, drained = false;
  const repeats = new Map();
  function requestSavedPage(event) {
    const index = event.page_index;
    const binary = event.stream === 'gzip-binary-v1';
    let why;
    if (event.origin_revision !== memory.revision) why = 'PAGE_ORIGIN';
    else if (binaryStarted || !Number.isSafeInteger(index) || index < 0 || index >= pageCount ||
        index > nextPage || (repeats.get(index) ?? 0) >= 3 ||
        (binary && (index !== 0 || pageRequests !== 0))) why = 'PAGE_INDEX';
    else if (event.stream != null && !binary) {
      const value = event.stream;
      // Do not log any server-supplied stream strings or object content.
      noteContext('STREAM_OTHER',typeof value === 'string' ? 0 :
        Array.isArray(value) ? 2 : typeof value === 'object' ? 1 : 3);
      why = 'PAGE_STREAM';
    }
    if (why) { noteContext(why); throw Error('Memory archive'); }
    if (!pageRequests) noteContext(binary ? 'STREAM_GZIP' : 'STREAM_TEXT');
    if (sendHistoryPage(index,binary) !== true) {
      noteContext('PAGE_BUSY');
      throw Error('Memory archive');
    }
    pageRequests++;
    if (binary) {
      binaryStarted = true;
      noteContext('BINARY_START');
      if (waitingForPage) {
        clearTimeout(trialTimer);
        trialTimer = setTimeout(() => {
          if (ended || drained) return;
          noteContext('BINARY_TIMEOUT');
          stop();
          close(Error('History transfer timeout'));
        },26000);
      }
      return;
    }
    repeats.set(index,(repeats.get(index) ?? 0) + 1);
    nextPage = Math.max(nextPage,index+1);
    noteContext('PAGE_QUEUED',index);
    if (waitingForPage) {
      clearTimeout(trialTimer);
      trialTimer = setTimeout(finishProbe,3000);
    }
  }
  function historyDrained() {
    if (ended || !binaryStarted || drained) return;
    drained = true;
    noteContext('BINARY_DRAIN');
    if (!waitingForPage) return;
    clearTimeout(trialTimer);
    // Allow time for service validation errors after the local queue drains.
    trialTimer = setTimeout(finishProbe,2500);
  }
  function finishProbe() {
    if (ended) return;
    if (waitingForPage) noteContext(pageRequests ? 'PAGE_DONE' : 'PAGE_NONE');
    stop();
    try { send({type:'session.close',event_id:randomUUID()}); } catch {}
    close(undefined, 'PROBE_CREATED');
  }
  function sampleRequest(event) {
    // This mode is never active for a real session. No device or vault access.
    if (event?.type === 'telemetry.frame') return;
    if (binaryStarted && event?.type === 'memory.update') {
      noteContext('BINARY_UPDATE');
      return;
    }
    if (event?.type !== 'memory.history.request') return finishProbe();
    if (paged) return requestSavedPage(event);
    let why;
    if (event.origin_revision !== memory.revision) why = 'PAGE_ORIGIN';
    else if (event.page_index !== 0 || pageRequests >= 3) why = 'PAGE_INDEX';
    else if (event.stream != null) why = 'PAGE_STREAM';
    if (why) { noteContext(why); throw Error('Memory archive'); }
    pageRequests++;
    trialChunks.forEach((data,chunk_index) => send({type:'memory.history.page',
      event_id:randomUUID(),origin_revision:memory.revision,page_index:0,
      chunk_index,chunk_count:trialChunks.length,data}));
    noteContext('PAGE_SENT',trialChunks.length);
  }
  function observe(meta) {
    if (!meta) return;
    const w = meta.window_index, r = meta.state_revision;
    if (Number.isSafeInteger(w) && w >= 0 && w !== lastWindow) {
      noteContext(lastWindow === undefined ? 'WINDOW' : 'WINDOW_CHANGED',w);
      lastWindow = w;
    }
    if (Number.isSafeInteger(r) && r >= 0 && r !== lastRevision) {
      noteContext('REVISION',r);
      lastRevision = r;
    }
  }
  // Keep only a bounded FIFO of wire strings. Frame, safety and command
  // events continue on the protocol thread while Android syncs the journal.
  let tail = Promise.resolve(), depth = 0, queuedBytes = 0, peak = 0;
  let chunkBarrier;
  function receiveUpdate(event, data) {
    if (!memory) throw Error('Unsupported Skydive event');
    const bytes = Buffer.byteLength(data);
    if (depth >= 160 || queuedBytes + bytes > 2 * 1024 * 1024) throw Error('Memory backlog');
    queuedBytes += bytes;
    depth++;
    if (depth > peak) {
      peak = depth;
      noteContext('SAVE_DEPTH',peak);
    }
    const next = tail.then(async () => {
      try {
        if (ended) return;
        const raw = await saveMemory(data);
        if (ended) return;
        let result;
        try { result = JSON.parse(raw); } catch { throw Error('Memory malformed'); }
        if (!result || typeof result !== 'object') throw Error('Memory malformed');
        if (result.partial === true) {
          if (!partial) noteContext('CHUNK');
          partial = true;
          return;
        }
        partial = false;
        acknowledge(result);
      } catch (e) {
        if (!ended) { stop(); throw e; }
      } finally {
        depth--;
        queuedBytes -= bytes;
      }
    });
    // After a rejection stop() has invalidated the rest of the queue.
    tail = next.catch(() => {});
    if (event.chunk !== undefined) chunkBarrier = tail;
    return next;
  }
  function acknowledge(result) {
    if (!Number.isSafeInteger(result.revision) || result.revision < 0 ||
        typeof result.update_id !== 'string' || !['committed','rejected'].includes(result.outcome))
      throw Error('Memory malformed');
    send({type:'memory.updated',event_id:randomUUID(),...result});
    if (result.outcome !== 'committed')
      throw Error(result.reason === 'revision_conflict' ? 'Memory conflict' : 'Memory storage');
    noteContext('SAVED',result.revision);
  }
  function sendResult(body) {
    const event_id = randomUUID();
    results.add(event_id);
    // Keep every outstanding receipt up to the command session limit.
    if (results.size > 65536) throw Error('Command session limit reached');
    send({...body, event_id});
  }
  function deadline(reason = 'Skydive input handshake timed out') {
    const timer = setTimeout(() => {
      stop();
      close(Error(reason));
    }, timing.transport.skydiveHandshakeMs);
    timer.unref();
    return timer;
  }
  let timeout = deadline(), reconnect;

  // ICE may recover on this very same peer. Never renegotiate or replay
  // an instruction, especially when its delivery is still uncertain.
  function connection(state) {
    if (ended) return;
    if (state === 'connected' && disconnected) {
      clearTimeout(timeout);
      disconnected = false;
      reconnect.resolve();
      reconnect = undefined;
      linkChanged(true);
    } else if (state === 'disconnected' && active && !receipt) {
      if (disconnected) return;
      disconnected = true;
      // The embedded JS engine may predate Promise.withResolvers.
      let resolve;
      const promise = new Promise(done => { resolve = done; });
      reconnect = {promise, resolve};
      timeout = deadline('Skydive peer disconnected');
      linkChanged(false);
    } else if (['failed','disconnected','closed'].includes(state)) {
      stop();
      close(Error('Skydive peer ' + state));
    }
  }

  function submit(text, completion) {
    const event_id = randomUUID(), submission_id = randomUUID();
    receipt = {event_id, submission_id, completion};
    send({type:'input.text.append', source:'typed', text, event_id, submission_id});
  }
  // One outstanding submission. Never replay text after a missing receipt.
  async function append(text) {
    if (ended || !active) throw Error('No active Skydive session');
    // A follow-up taken off the kernel queue has not been sent yet. Wait
    // through the existing bounded ICE recovery, never resend after submit.
    if (reconnect) await reconnect.promise;
    if (ended || disconnected) throw Error('Skydive peer disconnected');
    if (receipt) throw Error('Skydive input already pending');
    validate(text);
    redirect();
    timeout = deadline();
    const completion = Promise.withResolvers();
    try { submit(text, completion); }
    catch {
      stop();
      close(Error('Could not send Skydive instruction'));
    }
    return completion.promise;
  }
  function answer(body) {
    const {session, transport} = body ?? {};
    if (ended || id || transport?.type !== 'webrtc' || typeof transport.sdp !== 'string' ||
        !transport.sdp.trim() || (transport.dcid !== undefined && transport.dcid !== channelOptions.id))
      throw Error('Invalid Skydive answer');
    id = identifier(session?.id, 'session');
    return {type:'answer', sdp:transport.sdp};
  }
  function stop() {
    clearTimeout(timeout);
    ended = true;
    clearTimeout(trialTimer);
    reconnect?.resolve();
    results.clear();
    receipt?.completion?.reject(Error('Skydive ended before input receipt'));
    instruction = receipt = undefined;
  }
  function disconnect() {
    const notify = !ended && (active || receipt !== undefined);
    stop();
    // The display must still be released if the channel has already failed.
    if (notify) {
      try { send({type:'session.close', event_id:randomUUID()}); } catch {}
    }
  }
  async function receive(data) {
    if (ended) return;
    try {
      if (typeof data !== 'string' || Buffer.byteLength(data) > 65536) throw Error('Invalid Skydive event');
      let event;
      try { event = JSON.parse(data); } catch { throw Error('Invalid Skydive JSON'); }
      const kind = ['session.created','input.accepted','telemetry.frame','computer.commands',
        'computer.label.updated','computer.safety.started','computer.safety.finished','memory.update',
        'tool.call','error','closed','memory.history.request'].indexOf(event?.type);
      noteContext('RX',kind + 1);
      if (event?.type === 'error') throw serviceError(event, !active && !receipt);
      if (waitingForPage) {
        if (event?.type === 'session.created') throw Error('Skydive session mismatch');
        return sampleRequest(event);
      }
      if (event?.type === 'closed') {
        if (!active || event.reason !== 'server_closed') throw Error('Unexpected Skydive closure');
        stop();
        close(undefined, "SERVER_CLOSED");
        return;
      }
      if (!id) throw Error('Skydive answer required');
      if (event?.type === 'session.created') {
        noteContext('CREATED');
        if (active || receipt || event.session?.id !== id) {
          noteContext(event.session?.id === id ? 'DUPLICATE' : 'ID_MISMATCH');
          throw Error('Skydive session mismatch');
        }
        observe(event.session);
        if (event.session.history != null) noteContext('HISTORY');
        if (memory) {
          const history = event.session.history;
          const identity = history?.id === memory.id && history?.number === memory.number;
          // A checkpoint has no full snapshot to fall back on. Require all descriptor
          // fields, including presence or absence of the optional sequence.
          const resume = memory.resume === true;
          const fields = ['resume','retention_days','remaining_items','last_item_sequence'];
          const mismatch = identity && (resume || paged || (probe && trialChunks)) ? fields.findIndex(k => history[k] !== memory[k]) : -1;
          const sameHistory = identity && mismatch === -1;
          if (mismatch !== -1) noteContext('DESCRIPTOR_MISMATCH',mismatch);
          const sameRevision = event.session.state_revision === memory.revision;
          if (!sameHistory) noteContext(history == null ? 'NO_HISTORY' : 'WRONG_HISTORY');
          if (!sameRevision) noteContext(event.session.state_revision == null ? 'NO_REVISION' : 'WRONG_REVISION');
          const matched = voice && sameHistory && sameRevision;
          if (probe) {
            noteContext(matched ? 'TEST_MATCH' : 'TEST_UNCONFIRMED',memory.revision);
            if (matched && (paged || (Array.isArray(trialChunks) && trialChunks.length === 1 &&
                typeof trialChunks[0] === 'string' && trialChunks[0].length <= 44000 &&
                memory.remaining_items === 2 && !resume))) {
              clearTimeout(timeout);
              waitingForPage = true;
              noteContext('PAGE_WAIT');
              trialTimer = setTimeout(finishProbe, paged ? 7500 : 3000);
              return;
            }
          }
          else {
            if (!matched) throw Error('Memory unconfirmed');
            noteContext(resume ? 'CHECKPOINT_MATCH' : memory.revision === 0 ? 'ACCEPTED' : 'RESTORED',memory.revision);
          }
        }
        if (probe) return finishProbe();
        if (voice) {
          clearTimeout(timeout);
          active = true;
          // Only forward a fixed category from a matching created event.
          const model = event.session.model;
          const label = model == null ? '' : model === 'sd-ultrafast' || model === 'sd-fast' ? model : 'other';
          if (newCallNote !== undefined) {
            // This is a single user-approved follow-up after identity and revision match.
            // Continue serving history and terminal commands, but wait for the matching
            // text receipt before enabling capture, microphone or ordinary commands.
            waitingModel = label;
            timeout = deadline();
            submit(newCallNote);
            newCallNote = undefined;
            noteContext('NOTE_SENT');
          } else ready(label);
          return;
        }
        submit(instruction);
        instruction = undefined;
        return;
      }
      if (event?.type === 'input.accepted') {
        if (active && event.delivery === 'inference_transport' && event.submission_id == null &&
            results.delete(event.client_event_id)) {
          onStage?.('resultReceipt');
          return;
        }
        if (voice && active && !receipt && event.delivery === 'inference_transport') return;
        if (!receipt || event.delivery !== 'inference_transport' ||
            event.client_event_id !== receipt.event_id ||
            (event.submission_id !== undefined && event.submission_id !== receipt.submission_id)) {
          onStage?.(event.delivery !== 'inference_transport' ? 'otherDelivery'
            : results.has(event.client_event_id) ? 'resultWithSubmission'
            : receipt ? 'mismatchedReceipt' : 'unmatchedReceipt');
          throw Error('Invalid Skydive input receipt');
        }
        receipt.completion?.resolve();
        receipt = undefined;
        clearTimeout(timeout);
        if (waitingModel !== undefined) {
          const label = waitingModel;
          waitingModel = undefined;
          noteContext('NOTE_ACCEPTED');
          ready(label);
        } else if (!active) {
          active = true;
          ready();
        }
        return;
      }
      if (!active)
        throw Error('Skydive instruction not accepted');
      if (event?.type === 'telemetry.frame') {
        if (!sawTelemetry) { noteContext('TELEMETRY'); sawTelemetry = true; }
        if (!sawTotals && (event.frame_token_totals || event.token_totals)) {
          noteContext('TOTALS'); sawTotals = true;
        }
        observe(event); observe(event.metrics?.engine);
        return;
      }
      if (event?.type === 'memory.update') {
        if (!memory) noteContext('UNREQUESTED');
        return await receiveUpdate(event, data);
      }
      if (paged && event?.type === 'memory.history.request') {
        if (disconnected) throw Error('Memory archive');
        return requestSavedPage(event);
      }
      if (event?.type === 'memory.history.request' || event?.type?.startsWith?.('memory.attachment.')) {
        noteContext('ARCHIVE');
        throw Error(memory ? 'Memory archive' : 'Unsupported Skydive event');
      }
      if (event?.type === 'computer.commands') {
        // Never run a command across an unfinished chunk transfer.
        if (chunkBarrier) {
          const barrier = chunkBarrier;
          await barrier;
          if (ended) return;
          if (chunkBarrier && chunkBarrier !== barrier) throw Error('Memory incomplete');
          chunkBarrier = undefined;
        }
        if (partial) throw Error('Memory incomplete');
      }
      if (event?.type === 'computer.label.updated') {
        const label = event.label?.text ?? event.label ?? event.text;
        if (!receipt && !disconnected && typeof label === 'string' && label.trim() && label.length <= 8192)
          await onLabel?.(label, event.input_video_capture_ntp_ms);
        return;
      }
      if (event?.type === 'tool.call') {
        // Like the Mac client, declare no local tools. Only the parent Codex turn owns MCP.
        sendResult({type:'tool.result.submit', call_id:identifier(event.call_id, 'call'),
          status:'failed', output:'Tool not declared by Skydive.'});
        return;
      }
      if (!['computer.commands','computer.safety.started','computer.safety.finished'].includes(event?.type))
        throw Error('Unsupported Skydive event');
      await commands(event, (result, terminal) => {
        if (ended) return;
        if (result.status === 'skipped') onStage?.('skipped');
        sendResult({type:'computer.command.results', results:[result], held_modifiers:[]});
        if (terminal) {
          // Match the actual terminal acknowledgement. A preview, cancelled
          // command or different command in the batch cannot label this exit.
          const type = Array.isArray(event.updates) && result.status === 'succeeded'
            ? event.updates.find(u => u?.op === 'ready' && u.command_id === result.command_id)?.command?.type
            : undefined;
          disconnect();
          close(undefined, type === 'computer.hangup' ? 'HANGUP' :
            type === 'computer.stop' ? 'STOP_COMMAND' : 'FINISHED');
        }
      }, Boolean(receipt) || disconnected);
    } catch (error) {
      stop();
      throw error;
    }
  }
  return {answer, receive, stop, disconnect, append, connection, historyDrained};
}
