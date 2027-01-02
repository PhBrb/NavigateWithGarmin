#!/usr/bin/env python3
"""Shows what takes how much time in the watch app.

Build the app with the compiler option -k and use it on the watch for a few minutes. It writes
GARMIN/APPS/LOGS/<name>.PRF, an event for every call and return, which soon gets large. The profiler of Garmin's
simulator reads it too, but may show wrong names of functions.

    read_profile.py NAME.PRF NAME.prg.debug.xml [api.debug.xml] [--lines 40] [--under Class.function]

The .debug.xml must come from the same build. api.debug.xml is in the bin folder of the SDK and gives names to
functions of Garmin. The one from the folder of the watch is right for a profile from that watch. Times include what the measuring itself costs, which is most where a function is called often.
"""
import argparse
import bisect
import collections
import re


# Functions of the watch itself, by the last four digits of their address. The files do not name them.
NATIVE = {
    0x16f: 'Array.size', 0x169: 'Array.add', 0x10b: 'Dc.drawLine', 0x113: 'Dc.setColor', 0x114: 'Dc.setPenWidth',
    0x10e: 'Dc.fillPolygon', 0x10c: 'Dc.fillCircle', 0x104: 'Dc.clear', 0x0c4: 'System.getClockTime',
    0x11a: 'drawing the finished map (probably Dc.drawBitmap2)',
}


def fields(data):
    """The messages of the file. Each has a length and then numbered values, all as varints."""
    pos, size = 0, len(data)

    def number(pos):
        value = shift = 0
        while True:
            byte = data[pos]
            pos += 1
            value |= (byte & 127) << shift
            if byte < 128:
                return value, pos
            shift += 7

    while pos < size:
        try:
            length, pos = number(pos)
            end = pos + length
            message = {}
            while pos < end:
                key, pos = number(pos)
                message[key >> 3], pos = number(pos)
        except IndexError:      # the app ended in the middle of a message
            return
        yield message


class Names:
    def __init__(self, files):
        self.starts, self.names, self.symbols = [], [], {}
        found = []
        for file in files:
            with open(file, encoding='utf-8', errors='replace') as f:
                text = f.read()
            for entry in re.findall(r'<functionEntry[^>]*>', text):
                value = dict(re.findall(r'(\w+)="([^"]*)"', entry))
                if 'startPc' in value:
                    name = value['name'].replace('&lt;', '<').replace('&gt;', '>')
                    name = re.sub(r'^<globals/.*<>(.+)>$', r'\1', name)     # private
                    found.append((int(value['startPc']), int(value['endPc']), value['parent'].replace('globals/', '') + '.' + name))
        found.sort()
        self.found = found
        self.starts = [f[0] for f in found]

    def of(self, address):
        i = bisect.bisect_right(self.starts, address) - 1
        if i >= 0 and address <= self.found[i][1]:
            return self.found[i][2]
        if address >> 28 == 4:
            return NATIVE.get(address & 0xffff, 'native ' + hex(address))
        return 'code ' + hex(address)


def measure(data, names, under):
    total, own, calls = collections.Counter(), collections.Counter(), collections.Counter()
    longest = collections.Counter()
    stack = []          # name, start, time in calls from there, whether it is already on the stack
    active = collections.Counter()
    first = last = None
    unmatched = 0
    messages = fields(data)
    ticks = next(messages).get(3, 1_000_000)
    cache = {}
    for m in messages:
        time = m.get(1)
        if time is None:
            continue
        first = time if first is None else first
        last = time
        if m.get(3) == 3:
            if not stack:
                unmatched += 1
                continue
            name, start, inner = stack.pop()
            active[name] -= 1
            spent = time - start
            if stack:
                stack[-1][2] += spent
            if under is None or name == under or active[under] > 0:
                own[name] += spent - inner
                calls[name] += 1
                longest[name] = max(longest[name], spent)
                if active[name] == 0:
                    total[name] += spent
        else:
            address = m.get(2, 0)
            if address not in cache:
                cache[address] = names.of(address)
            stack.append([cache[address], time, 0])
            active[cache[address]] += 1
    return total, own, calls, longest, ((last or 0) - (first or 0)) / ticks, ticks, unmatched


def main():
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('profile')
    parser.add_argument('names', nargs='+', help='.debug.xml files')
    parser.add_argument('--lines', type=int, default=40)
    parser.add_argument('--under', help='only what this function calls')
    parser.add_argument('--by', choices=['own', 'total'], default='own')
    args = parser.parse_args()
    with open(args.profile, 'rb') as f:
        data = f.read()
    total, own, calls, longest, seconds, ticks, unmatched = measure(data, Names(args.names), args.under)
    busy = sum(own.values()) / ticks
    if not busy or not seconds:
        print('Nothing was measured')
        return
    print(f'{seconds:.0f} s measured, {busy:.1f} s of them in the app ({100 * busy / seconds:.1f} %)'
          + (f', {unmatched} returns without a call' if unmatched else ''))
    print(f'{"own ms":>9} {"share":>6} {"total ms":>9} {"calls":>8} {"longest ms":>10}  function')
    for name, _ in (own if args.by == 'own' else total).most_common(args.lines):
        print(f'{own[name] * 1000 / ticks:9.1f} {100 * own[name] / ticks / busy:5.1f}% {total[name] * 1000 / ticks:9.1f}'
              f' {calls[name]:8} {longest[name] * 1000 / ticks:10.1f}  {name}')


if __name__ == '__main__':
    main()
