"""Offline design exercise. Synthetic history only. No network or Android access.
The JSON wrapper is a test fixture, not a verified Skydive wire format.
"""
from dataclasses import dataclass, replace
from base64 import b64encode
import json
import unittest

PAGE = 256 * 1024
CHUNK = 32 * 1024

def encode(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(',', ':'), sort_keys=True).encode()

def pack(rows, budget):
    size, batch = 2, []
    for row in rows:
        if len(row) + 2 > budget:
            raise ValueError('oversize row needs separate handling')
        if size + len(row) + bool(batch) > budget:
            yield b'[' + b','.join(batch) + b']'
            batch, size = [], 2
        size += len(row) + bool(batch)
        batch.append(row)
    if batch:
        yield b'[' + b','.join(batch) + b']'

@dataclass(frozen=True)
class Binding:
    account: str
    history_id: str
    number: int
    revision: int
    last_update_id: str | None
    confirmed: bool
    last_activity: int

def eligible(binding, current_account, now, current_revision, last_update_id, *, opted_in, explicit_resume):
    # Conservative local policy, not an assertion of server eligibility.
    return bool(opted_in and explicit_resume and binding.confirmed and binding.history_id
                and binding.account == current_account and binding.number > 0
                and 0 <= now - binding.last_activity < 28800
                and binding.revision == current_revision
                and binding.last_update_id == last_update_id)

class Archive:
    def __init__(self, rows, origin, head_budget):
        rows = list(rows)
        if len(rows) != len({r['id'] for r in rows}):
            raise ValueError('duplicate ID')
        self.origin = origin
        self.next_index = 0
        ordered = sorted(rows, key=lambda r: (-r['created'], r['id'].encode()))
        self.head, deferred, size = [], [], 2
        for row in ordered:
            if row.get('attachments'):
                raise ValueError('unsupported attachment')
            raw = encode(row)
            if deferred or size + len(raw) + bool(self.head) > head_budget:
                deferred.append(raw)
            else:
                size += len(raw) + bool(self.head)
                self.head.append(raw)
        self.remaining = len(deferred)
        self.pages = tuple(pack(deferred, PAGE))

    def read(self, origin, index):
        if (origin != self.origin or type(index) is not int or index < 0 or
                index > self.next_index or index >= len(self.pages)):
            raise ValueError('unbound request or cursor gap')
        data = self.pages[index]
        self.next_index = max(index + 1, self.next_index)
        return tuple(data[i:i+CHUNK] for i in range(0, len(data), CHUNK))

def fixtures():
    return [dict(id=f'i{i:05}',created=i//4,kind='user_text',text='☀️ trip '+str(i)+'·'*96)
            for i in reversed(range(7500))]

class Lab(unittest.TestCase):
    def test_boundaries(self):
        b = Binding('acct','session',7,1765,'u1765',True,1000)
        def check(row=b, now=1001, consent=True, resume=True):
            return eligible(row,'acct',now,1765,'u1765',opted_in=consent,explicit_resume=resume)
        self.assertTrue(check())
        self.assertTrue(check(now=29799))
        for row in (replace(b,confirmed=False),replace(b,revision=1),replace(b,account='other'),
                    replace(b,last_update_id='wrong'),replace(b,history_id='')):
            self.assertFalse(check(row))
        self.assertFalse(check(now=29800))
        self.assertFalse(check(consent=False))
        self.assertFalse(check(resume=False))

    def test_roundtrip(self):
        src = fixtures()
        a = Archive(src,1765,96*1024)
        expected = sorted(src, key=lambda r: (-r['created'],r['id']))
        self.assertEqual(len(src),len(a.head)+a.remaining)
        found = list(map(json.loads, a.head))
        for i in range(len(a.pages)):
            chunks = a.read(1765,i)
            self.assertTrue(all(0<len(x)<=CHUNK for x in chunks))
            for j, chunk in enumerate(chunks):
                sample = dict(type='memory.history.page',event_id='0'*36,origin_revision=1765,
                              page_index=i,chunk_count=len(chunks),chunk_index=j,
                              data=b64encode(chunk).decode())
                self.assertLess(len(encode(sample)),65536)
            self.assertLessEqual(len(b''.join(chunks)),PAGE)
            found.extend(json.loads(b''.join(chunks)))
        self.assertEqual(expected,found)

    def test_origin_and_repeat(self):
        src = fixtures()
        a = Archive(src,1765,96*1024)
        for args in ((1766,0),(1765,1),(1765,-1),(1765,False)):
            self.assertRaises(ValueError,a.read,*args)
        first = a.read(1765,0)
        a.read(1765,1)
        src.clear()
        self.assertEqual(first,a.read(1765,0))
        self.assertRaises(ValueError,a.read,1765,len(a.pages))

    def test_unsupported_inputs(self):
        r=fixtures()[0]
        self.assertRaises(ValueError,Archive,[r,r],1,1)
        self.assertRaises(ValueError,Archive,[dict(r,attachments=[{}])],1,1)
        self.assertRaises(ValueError,Archive,[dict(r,text='x'*PAGE)],1,1)
        self.assertEqual(0,Archive([r],1,1024).remaining)

if __name__ == '__main__':
    fixture = Archive(fixtures(),1765,96*1024)
    print('included',len(fixture.head),'deferred',fixture.remaining,'pages',len(fixture.pages),
          'chunks',sum(len(fixture.read(1765,i)) for i in range(len(fixture.pages))))
    unittest.main(verbosity=2)
