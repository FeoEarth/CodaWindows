// SPDX-License-Identifier: AGPL-3.0-or-later
// Node >= 18. Exercises the shipped page JavaScript separately from the COM integration test.
'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const source = fs.readFileSync(path.join(__dirname, '../../src/main/resources/system/coda-page.js'), 'utf8');

function load(fetch) {
  const queue = [];
  const channel = new EventTarget();
  channel.postMessage = message => queue.push(JSON.parse(message));
  class XHR extends EventTarget {}
  const page = {
    chrome: {webview: channel}, document: {currentScript: {dataset: {document: 'new', fetch: String(fetch)}}},
    location: {href: 'https://example.org/page'}, XMLHttpRequest: XHR, URL, Event, Request, Response,
    setTimeout, clearTimeout, DOMException
  };
  page.window = page;
  vm.runInNewContext(source, page);
  assert.deepEqual(queue.shift(), {type: 'ready', id: '', data: null, documentId: 'new'});
  const reply = (request, data, documentId = 'new') => {
    channel.dispatchEvent(new MessageEvent('message', {
      data: JSON.stringify({id: request.id, data, documentId})
    }));
  };
  return {page,queue,reply};
}

test('script runs globally, evaluation awaits results and redacts page exceptions', async () => {
  const {page, queue} = load(false);
  assert.equal(page.webkit,undefined);
  await page.codaEvaluate('a','window.n = 40',{},true);
  await page.codaEvaluate('b','return await Promise.resolve(window.n + x)',{x:2},false);
  await page.codaEvaluate('c','throw Error("signed private URL")',{},false);
  assert.deepEqual(queue.map(r => [r.id,r.type,r.data]),[['a','ok',null],['b','ok',42],['c','error',null]]);
});

test('codaFetch discards a reply belonging to a previous document', async () => {
  const {page, queue,reply} = load(true);
  const request = {url: 'https://api.example.org/result',method: 'GET'};
  const promise = page.webkit.messageHandlers.codaFetch.postMessage(request);
  const event = queue.shift();
  assert.equal(event.type,'fetch');
  assert.deepEqual(event.data,request);
  reply(event,{status: 500},'old');
  reply(event,{status: 302,headers:{location: 'https://example.org/'},body:''});
  assert.equal((await promise).status,302);
});

test('fetch and XHR route through the bounded request channel', async () => {
  const {page,queue,reply} = load(false);
  const promise = page.fetch('https://example.org/ping');
  const get = queue.shift();
  assert.equal(get.type,'request');
  reply(get,{status: 200,body:'ok',url:get.data.url,headers:{}});
  assert.equal(await (await promise).text(),'ok');
  const xhr = new page.XMLHttpRequest();
  const finished = new Promise(resolve => xhr.addEventListener('loadend',resolve));
  xhr.open('post','/form');
  xhr.setRequestHeader('Content-Type','application/json');
  xhr.responseType = 'json';
  xhr.send('{}');
  const post = queue.shift();
  assert.equal(post.data.url,'https://example.org/form');
  assert.equal(post.data.method,'POST');
  reply(post,{status:200,url:post.data.url,body:'{"accepted":true}',headers:{}});
  await finished;
  assert.equal(xhr.response.accepted,true);
});

test('timeout releases the slot and late replies cannot finish a reused XHR', async () => {
  const {page, queue, reply} = load(false);
  const xhr = new page.XMLHttpRequest();
  const events = [];
  for (const name of ['abort','error','timeout','load','loadend'])
    xhr.addEventListener(name, () => events.push(name));
  xhr.open('POST','/send');
  xhr.timeout = 1;
  xhr.send('fixture');
  const expired = queue.shift();
  await new Promise(resolve => xhr.addEventListener('loadend',resolve,{once:true}));
  assert.equal(xhr.status,0);
  assert.equal(xhr.readyState,4);
  assert.deepEqual(events,['timeout','loadend']);
  assert.equal(queue.length,0);

  for (let i = 0; i < 13; i++) {
    xhr.open('GET','/pending');
    xhr.send();
    xhr.abort();
    assert.ok(queue.shift());
  }
  events.length = 0;
  xhr.open('GET','/new');
  xhr.timeout = 0;
  xhr.send();
  reply(expired,{status:200,body:'stale',headers:{}});
  const fresh = queue.shift();
  reply(fresh,{status:200,url:fresh.data.url,body:'fresh',headers:{'x-code':'OK'}});
  await new Promise(resolve => setTimeout(resolve,10));
  assert.deepEqual(events,['load','loadend']);
  assert.equal(xhr.responseText,'fresh');
  assert.equal(xhr.getResponseHeader('X-Code'),'OK');
  xhr.open('GET','/another');
  assert.equal(xhr.getAllResponseHeaders(),'');
  assert.equal(xhr.status,0);
});
