"""Writes protocol/vectors/repeater.json.

Every expected value comes from the formulas in protocol/REPEATER.md as written here, apart from any port, or from a case
worked by hand. Standard library only: python conformance/repeater_reference.py
"""
import cmath, json, math, os

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'protocol', 'vectors', 'repeater.json')
C, K_DB = 299_792_458.0, 10 * math.log10(1.380649e-23)
INF = None  # JSON has no infinity: null stands for "no such noise"

def db(x): return 10 * math.log10(x)
def lin(x): return 10 ** (x / 10)
def isotropic_area_db(f): return db((C / f) ** 2 / (4 * math.pi))
def path_loss_db(m, f): return 20 * math.log10(4 * math.pi * m * f / C)

def bisect(f, lo, hi):
    """Root of a rising function."""
    for _ in range(200):
        mid = (lo + hi) / 2
        lo, hi = (mid, hi) if f(mid) < 0 else (lo, mid)
    return (lo + hi) / 2

# Smoothness of the Rapp curve whose output is 1.5 dB under saturation where it is compressed by 1 dB.
def rapp(x, s): return x / (1 + x ** s) ** (1 / s)
def gap(s): return -db(rapp((lin(1) ** s - 1) ** (1 / s), s))
S = bisect(lambda s: 1.5 - gap(s), 1, 20)
def power(kind, x): return 4 * x / (1 + x) ** 2 if kind == 'twta' else rapp(x, S)
def phase(kind, x): return math.pi / 3 * x / (1 + x) if kind == 'twta' else 0.0
def obo(kind, ibo): return -db(power(kind, lin(-ibo)))
def ibo_for(kind, target): return -bisect(lambda p: target - obo(kind, -p) if kind == 'sspa' else -(obo(kind, -p) - target), -200, 0 if kind == 'twta' else 60)

def carrier_to_im3(kind, ibo, n=200_000):
    """Two equal tones: Fourier series of the output envelope over one beat, by the midpoint rule."""
    total = lin(-ibo); c1 = c3 = 0
    for i in range(n):
        t = math.pi * (i + 0.5) / n * 2; x = math.cos(t)
        p = 2 * total * x * x  # envelope power; its mean is the total input
        y = math.copysign(math.sqrt(power(kind, p)), x) * cmath.exp(1j * phase(kind, p))
        c1 += y * math.cos(t); c3 += y * math.cos(3 * t)
    c1, c3 = 2 * abs(c1) / n, 2 * abs(c3) / n
    # c1 cos(t) is two tones of c1 / 2 each.
    curve, tone = 20 * math.log10(c1 / c3), 20 * math.log10(c1 / 2)
    return curve if kind == 'twta' else min(curve, 2 * (-1.5 + 10 - tone))

def combine(*terms):
    t = [lin(-x) for x in terms if x is not None]
    return -db(sum(t)) if t else INF

BASE = dict(sfdDbwM2=-88, gOverTDbK=-2, eirpDbw=36, amplifier='twta', gainMode='fgm', receiveHz=6e9, bandwidthHz=36e6)
def operate(ch, carriers):
    n0 = K_DB - ch['gOverTDbK']
    total = sum(lin(c['isotropicDbw']) for c in carriers) + lin(n0) * ch['bandwidthHz']
    ibo = drive = ch['sfdDbwM2'] + isotropic_area_db(ch['receiveHz']) - db(total)
    if ch['gainMode'] == 'alc':
        held = ibo_for(ch['amplifier'], ch['alcOboDb'])
        drive = held + max(0, ibo - held - ch['alcRangeDb'])
    back = max(0, obo(ch['amplifier'], drive)); out = ch['eirpDbw'] - back
    heard = [c for c in carriers if c['isotropicDbw'] - n0 - db(c['bandwidthHz']) > -10]
    im = carrier_to_im3(ch['amplifier'], drive) if len(heard) > 1 else INF
    result = []
    for c in carriers:
        eirp = out + c['isotropicDbw'] - db(total); up = c['isotropicDbw'] - n0
        cim = INF if im is None else eirp - (out - im - db(ch['bandwidthHz']))
        result.append(dict(eirpDbw=eirp, receiveCn0DbHz=up, intermodulationCn0DbHz=cim, upstreamCn0DbHz=combine(up, cim)))
    return dict(inputBackoffDb=ibo, outputBackoffDb=back, carrierToIm3Db=im, carriers=result)

def rounded(v):
    if isinstance(v, float): return round(v, 4)
    if isinstance(v, dict): return {k: rounded(x) for k, x in v.items()}
    if isinstance(v, list): return [rounded(x) for x in v]
    return v

cases = []
def case(name, source, given, expect): cases.append(dict(name=name, source=source, **given, expect=rounded(expect)))
def operating(name, source, levels, **change):
    ch = {**BASE, **change}; carriers = [dict(isotropicDbw=p, bandwidthHz=10e6) for p in levels]
    case(name, source, dict(op='operate', channel=ch, carriers=carriers), operate(ch, carriers))

# 72 dBW at 6 GHz from 38,610 km, by hand: the loss is 199.75 dB, so -127.75 dBW reach the satellite, C/N0 is
# -127.75 - 2 + 228.60 = 98.85 dB-Hz, and the flux is 72 - 10 log(4 pi d^2) = -90.73 dBW/m^2, 2.73 dB under the SFD.
hand = round(72 - path_loss_db(38_610e3, 6e9), 4)
assert abs(hand + 127.75) < 0.01 and abs(72 - db(4 * math.pi * 38_610e3 ** 2) + 90.73) < 0.01
F = 'formulas in REPEATER.md'
operating('one-carrier', 'worked by hand: C/N0 98.85 dB-Hz, 2.73 dB under saturation', [hand])
assert abs(cases[0]['expect']['carriers'][0]['receiveCn0DbHz'] - 98.85) < 0.01 and abs(cases[0]['expect']['inputBackoffDb'] - 2.73) < 0.03
operating('saturated', 'definition of the saturation flux density: no back-off, the full EIRP', [round(-88 + isotropic_area_db(6e9), 4)], gOverTDbK=40)
operating('overdriven', F, [hand + 8])
operating('two-carriers', F, [hand, hand - 6])
operating('two-carriers-backed-off', F, [hand - 15, hand - 15])
operating('two-carriers-solid-state', F, [hand - 3, hand - 3], amplifier='sspa')
operating('level-held', F, [hand - 10], gainMode='alc', alcOboDb=3, alcRangeDb=20)
operating('level-lost', F, [hand - 40], gainMode='alc', alcOboDb=3, alcRangeDb=20, gOverTDbK=10)
operating('level-held-solid-state', F, [hand - 5, hand - 5], amplifier='sspa', gainMode='alc', alcOboDb=2, alcRangeDb=15)
operating('two-carriers-solid-state-intercept', F, [hand - 10.3, hand - 10.3], amplifier='sspa')
assert abs(cases[-1]['expect']['carrierToIm3Db'] - 43) < 0.5  # the curve alone gives over 55 dB
operating('level-held-two-carriers', F, [hand - 10, hand - 10], gainMode='alc', alcOboDb=3, alcRangeDb=20)
operating('weak-carrier-makes-no-products', F + '; the second carrier has -12 dB C/N', [hand, round(K_DB + 2 + 70 - 12, 4)])
assert cases[-1]['expect']['carrierToIm3Db'] is None
operating('noise-only', F, [])

# KLSAT-2 on the beam axis of its antenna, 6 dBi less 1 dB of line loss, 1 W, 500 K.
RELAY_KM = 42_164.0
def hop(name, source, **g):
    space = g['eirpDbw'] + g['gOverTDbK'] - path_loss_db(g['rangeKm'] * 1000, g['frequencyHz']) - g['extraLossDb'] - K_DB
    case(name, source, dict(op='relay', **g), dict(spaceHopCn0DbHz=space, cn0DbHz=combine(space, g['groundHopCn0DbHz'])))
hop('relay-return', F, eirpDbw=5, gOverTDbK=8.5, rangeKm=40_000, frequencyHz=2245e6, extraLossDb=1, groundHopCn0DbHz=90)
hop('relay-forward', F, eirpDbw=48.5, gOverTDbK=round(5 - db(500), 4), rangeKm=40_000, frequencyHz=2067e6, extraLossDb=1, groundHopCn0DbHz=90)
hop('relay-equal-hops', 'by hand: two equal noises are 3.01 dB more than one', eirpDbw=round(90 + K_DB + path_loss_db(4e7, 2.2e9), 4), gOverTDbK=0, rangeKm=40_000, frequencyHz=2.2e9, extraLossDb=0, groundHopCn0DbHz=90)
assert abs(cases[-1]['expect']['cn0DbHz'] - 86.99) < 0.001

def view(name, source, lon, craft, fov=10.5):
    at = (RELAY_KM * math.cos(math.radians(lon)), RELAY_KM * math.sin(math.radians(lon)), 0.0)
    d = [a - b for a, b in zip(craft, at)]; rng = math.hypot(*d)
    off = math.degrees(math.acos(max(-1, min(1, -sum(a * b for a, b in zip(d, at)) / rng / RELAY_KM))))
    along = max(0, min(1, -sum(a * b for a, b in zip(at, d)) / rng ** 2))
    behind = math.hypot(*(a + along * b for a, b in zip(at, d))) < 6378.137
    case(name, source, dict(op='view', lonDeg=lon, maxOffNadirDeg=fov, craftKm=craft), dict(rangeKm=rng, offNadirDeg=off, behindEarth=behind, inView=not behind and off <= fov))
R = 6928.0
view('view-below', 'by hand: 42164 - 6928 km, straight down', 0, [R, 0, 0])
view('view-far-side', 'by hand: Earth is between the two', 0, [-R, 0, 0])
view('view-over-the-pole', 'by hand: atan(6928 / 42164) = 9.33 degrees', 0, [0, 0, R])
view('view-narrow-field', 'as before, over a limit of 8.7 degrees', 0, [0, 0, R], 8.7)
view('view-just-past-the-limb', F, 0, [round(R * math.cos(math.radians(106)), 3), round(R * math.sin(math.radians(106)), 3), 0])
view('view-behind-the-limb', F, 0, [round(R * math.cos(math.radians(110)), 3), round(R * math.sin(math.radians(110)), 3), 0])
view('view-high-craft', 'over the limit although nothing is in the way', 90, [20_000, 0, 0])

doc = dict(about='Repeaters, see REPEATER.md. Written by conformance/repeater_reference.py. Levels are dBW, null is "no such noise".',
           tolerance=dict(db=0.02, km=0.5, deg=0.01), cases=cases)
with open(OUT, 'w', encoding='utf-8', newline='\n') as f: json.dump(doc, f, indent=1); f.write('\n')
print(f'{len(cases)} cases, Rapp smoothness {S:.4f}')
for c in cases: print(c['name'], json.dumps(c['expect'])[:230])
