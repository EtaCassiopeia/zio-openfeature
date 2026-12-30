#!/usr/bin/env python3
"""Makes the reject-*.ndjson beside the accept-*.ndjson: each is a recording with one fact altered, named in its note.

Usage: python3 alter.py <directory of the recordings>
"""
import copy
import json
import os
import sys

here = sys.argv[1]


def load(name):
    return [json.loads(line) for line in open(os.path.join(here, f'accept-{name}.ndjson'))]


def find(rows, event, nth=0, **fields):
    """The nth record of an event with these fields, from the end when nth is negative."""
    return [r for r in rows[1:] if r['event'] == event and all(r.get(k) == v for k, v in fields.items())][nth]


def write(name, source, note, change):
    rows = copy.deepcopy(load(source))
    rows = change(rows) or rows
    rows[0]['note'] = f'accept-{source} with one fact altered: {note}'
    with open(os.path.join(here, f'reject-{name}.ndjson'), 'w') as f:
        f.writelines(json.dumps(r, separators=(',', ':')) + '\n' for r in rows)


def setting(**values):
    return lambda rows: rows[0].update(values)


def field(event, nth=0, where=None, **values):
    return lambda rows: find(rows, event, nth, **(where or {})).update(values)


def without(event, nth=0, **where):
    return lambda rows: [r for r in rows if r is not find(rows, event, nth, **where)]


def swap_deliveries(rows):
    a, b = find(rows, 'LaneDeliver', kind='CONFIG'), find(rows, 'LaneDeliver', kind='ERROR')
    a['kind'], b['kind'] = b['kind'], a['kind']


def forward_the_held_ready(rows):
    end = find(rows, 'CallbackEnd')
    rows.insert(rows.index(end), {'tag': 'trace', 'event': 'Forward', 'tid': end['tid'], 'start': end['start'],
                                  'end': end['end'], 'accepted': True})


def late_failure_reopens(rows):
    s = find(rows, 'State', -1, tid='c1')
    s.update(circuit={'kind': 'Open', 'probing': False, 'reason': 'Failures', 'stale': False, 'successes': 0},
             epoch=s['epoch'] + 1)


write('probe-before-reset-timeout', 'ordinary', 'resetTimeout is a tick longer than when the probe was admitted', setting(resetTicks=5))
write('takeover-before-probe-timeout', 'takeover', 'probeTimeout is a tick longer than when the slot was taken over', setting(probeTicks=4))
write('late-outcome-counts', 'takeover', "the taken-over probe's failure re-opens the circuit", late_failure_reopens)
write('opening-not-announced', 'ordinary', 'the failure that opens the circuit hands nothing to the lane', without('EmitOwn'))
write('closing-without-a-signal', 'silent-close', "the poll before the closing read NOT_READY, not READY",
      field('DoCheckDelegateState', -1, {'answer': 'READY'}, answer='OTHER'))
write('closing-announced', 'silent-close', 'the status is READY at the end, as if the closing had been announced', field('Status', -1, **{'is': 'READY'}))
write('ready-forwarded-while-open', 'ordinary', 'the READY that finds a circuit opened by failures is handed to the lane',
      forward_the_held_ready)
write('events-swapped', 'ordinary', 'two events reach the SDK in the other order', swap_deliveries)
write('epoch-skipped', 'silent-open', 'the circuit moved once more than its records explain', lambda rows: find(rows, 'State', -1).update(epoch=find(rows, 'State', -1)['epoch'] + 1))
write('stale-since', 'silent-open', 'the open circuit has a later time than the ticker gave its thread', lambda rows: find(rows, 'State', -1).update(since=find(rows, 'State', -1)['since'] + 1))
write('interrupt-not-counted', 'interrupted', 'the first interrupted call leaves the failure count alone', field('State', 0, {'tid': 'c1', 'failures': 1}, failures=0))
write('orphan-counts', 'timed-out', 'what a timed-out evaluation answers later resets the circuit', lambda rows: find(rows, 'State', -1).update(epoch=find(rows, 'State', -1)['epoch'] + 1))
write('both-shutdowns-work', 'second-shutdown', 'the second shutdown() call does the work too', field('StopEnter', 0, {'tid': 's2'}, first=True))
write('unknown-event', 'silent-open', 'a record has a name Trace.tla does not know', lambda rows: find(rows, 'Tick').update(event='Tock'))
