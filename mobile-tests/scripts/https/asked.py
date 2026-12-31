# asked.py LOG [SINCE_MS]: who was asked for what, and what phones asked our own servers without one in between
import sys, json, re, collections
since = int(sys.argv[2]) if len(sys.argv) > 2 else 0
names = {8787: 'ours', 8791: 'ours too', 8795: 'Club', 8788: 'Space server', 8789: 'Space server 2'}
passed, direct, refused, wrong = (collections.Counter() for _ in range(4))
off = 0
for line in open(sys.argv[1]):
    try: one = json.loads(line)
    except ValueError: continue
    if one['at'] < since: continue
    # A test says when Club is off. Then ours have to do it, also for a while after it is back.
    if 'clubIsOff' in one: off = float('inf') if one['clubIsOff'] else one['at'] + 90_000; continue
    if 'refused' in one or 'failed' in one: refused[str(one.get('refused') or one.get('failed'))[:100]] += 1; continue
    if one['by'] in ('server', 'test'): continue
    path = re.sub(r'[0-9a-f]{16,}', '…', one['path'])
    if one['path'].startswith('/v1/forward'):
        to = one['to'].rsplit(':', 1)[-1]; passed[f"{names[one['port']]} passed on to {names.get(int(to) if to.isdigit() else 0, to)}"] += 1
        # The same people would see both. A question for keys says nothing about an account.
        if one['port'] in (8787, 8791) and one['path'] != '/v1/forward/key' and to in ('8787', '8791', '') and one['at'] > off: wrong[f"{names[one['port']]} {one['method']} {path} for {names.get(int(to) if to.isdigit() else 0, 'nobody named')}"] += 1
    else:
        # Our two servers keep chats, so a phone may only ask them to pass something on, or for a key that is the same for everybody.
        if one['port'] in (8787, 8791) and one['path'] != '/v1/sealed/key': wrong[f"{names[one['port']]} {one['method']} {path}"] += 1
        direct[f"{names[one['port']]} {one['method']} {path}"] += 1
print('PASSED ON:', '; '.join(f'{n} x {k}' for k, n in passed.most_common()) or 'NOTHING')
print('ASKED DIRECTLY:', '; '.join(f'{n} x {k}' for k, n in direct.most_common(25)) or 'nothing')
if refused: print('REFUSED:', '; '.join(f'{n} x {k}' for k, n in refused.most_common(6)))
ways = sum(passed.values())
if wrong: print('FAILED: ASKED OURS DIRECTLY, OR TOGETHER,', sum(wrong.values()), 'requests:', '; '.join(f'{n} x {k}' for k, n in wrong.most_common(12)))
if ways <= 20: print('FAILED: HARDLY ANYTHING WENT THROUGH A SERVER IN BETWEEN:', ways)
sys.exit(1 if wrong or ways <= 20 else 0)
