"""Writes environment.json, thermal.json and vehicle.json in this folder.

The values come from formulas and integrations written here apart from KLSAT's own code, and from other programs where a
case says so. Standard library only: python conformance/craft/reference.py
"""
import json, math, os

HERE = os.path.dirname(os.path.abspath(__file__))
EPOCH = 1797638400000
R0 = (-1461.4392202008657, 4015.271257407251, 5387.381291669464)
V0 = (-7.1557667365374265, -2.6044860954518247, 0.0)
MU, RE, J = 398600.4415, 6378.1363, {2: 1.0826267e-3, 3: -2.5326565e-6, 4: -1.6196216e-6}
A, F = 6378.137, 1 / 298.257223563
AU, SUN_R = 149597870.7, 695700.0

def dot(a, b): return sum(x * y for x, y in zip(a, b))
def cross(a, b): return (a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
def norm(a): return math.sqrt(dot(a, a))
def unit(a): n = norm(a); return tuple(x / n for x in a)
def add(a, b, k=1.0): return tuple(x + y * k for x, y in zip(a, b))

def gravity(p):
    """Gradient of the zonal potential, from Legendre polynomials by recursion."""
    r = norm(p); s = p[2] / r; P = [1.0, s]; D = [0.0, 1.0]
    for n in range(2, 5):
        P.append(((2 * n - 1) * s * P[n - 1] - (n - 1) * P[n - 2]) / n); D.append(n * P[n - 1] + s * D[n - 1])
    ur = -MU / r ** 2 * (1 - sum((n + 1) * j * (RE / r) ** n * P[n] for n, j in J.items()))
    us = -MU / r * sum(j * (RE / r) ** n * D[n] for n, j in J.items())
    return tuple((ur - us * s / r) * x / r + (us / r if i == 2 else 0) for i, x in enumerate(p))

def rk4(f, y, h):
    a = f(y); b = f(add(y, a, h / 2)); c = f(add(y, b, h / 2)); d = f(add(y, c, h))
    return tuple(v + h / 6 * (p + 2 * q + 2 * r + s) for v, p, q, r, s in zip(y, a, b, c, d))

def orbit(seconds, h=2.0):
    """States at the given times, which are multiples of [h]."""
    y = R0 + V0; out = {}; t = 0
    for n in range(int(max(seconds) / h) + 1):
        if n * h in seconds: out[n * h] = y
        y = rk4(lambda s: s[3:] + gravity(s[:3]), y, h)
    return out

def sidereal_deg(ms):
    """Greenwich mean sidereal time, IAU 1982, in its form in seconds."""
    t = (ms - 946728000000) / 86400000 / 36525
    return (67310.54841 + (876600 * 3600 + 8640184.812866) * t + 0.093104 * t * t - 6.2e-6 * t ** 3) / 240 % 360

def fixed(lat, lon, h):
    la, lo = math.radians(lat), math.radians(lon); e2 = F * (2 - F); n = A / math.sqrt(1 - e2 * math.sin(la) ** 2)
    return [(n + h) * math.cos(la) * math.cos(lo), (n + h) * math.cos(la) * math.sin(lo), (n * (1 - e2) + h) * math.sin(la)]

def lit_fraction(craft, sun, n=160):
    """Share of the solar disc whose rays miss the WGS 84 ellipsoid, by sampling the disc."""
    d = add(sun, craft, -1); u = unit(d); x = unit(cross(u, (0, 0, 1))); y = cross(u, x); free = total = 0
    q = (1, 1, 1 / (1 - F) ** 2)
    for i in range(n):
        for k in range(n):
            a, b = (2 * i + 1) / n - 1, (2 * k + 1) / n - 1
            if a * a + b * b > 1: continue
            total += 1; v = unit(add(add(d, x, a * SUN_R), y, b * SUN_R))
            aa = sum(w * c * c for w, c in zip(q, v)); bb = sum(w * c * p for w, c, p in zip(q, v, craft)); cc = sum(w * p * p for w, p in zip(q, craft)) - A * A
            if bb > 0 or bb * bb - aa * cc < 0: free += 1
    return free / total

def earth_view(deg, h, n=150):
    """Share of a plate's view that the Earth fills, added up over the visible disk."""
    a = math.radians(deg); normal = (math.sin(a), 0, math.cos(a)); rim = math.asin(1 / h); total = 0
    for i in range(n):
        t = (i + 0.5) * rim / n; st, ct = math.sin(t), math.cos(t)
        for k in range(n):
            total += max(0, normal[0] * st * math.cos((k + 0.5) * 2 * math.pi / n) + normal[2] * ct) * st
    return total * (rim / n) * (2 * math.pi / n) / math.pi

def rotate(q, v):
    t = tuple(2 * c for c in cross(q[:3], v)); return add(add(v, t, q[3]), cross(q[:3], t))

def tumble(inertia, axis, deg_s, seconds, torque=(0, 0, 0), wheel_max=None, h=0.05):
    """Free body with the gravity gradient and wheels. State: attitude, body rate, wheel momentum, position, velocity."""
    w0 = tuple(math.radians(deg_s) * c for c in unit(axis)); y = (0, 0, 0, 1) + w0 + (0, 0, 0) + R0 + V0
    def f(s):
        q, w, hw, p, v = s[:4], s[4:7], s[7:10], s[10:13], s[13:]
        n = math.sqrt(sum(c * c for c in q)); inv = (-q[0] / n, -q[1] / n, -q[2] / n, q[3] / n); u = rotate(inv, unit(p)); k = 3 * MU / norm(p) ** 3
        grav = tuple(k * c for c in cross(u, tuple(i * c for i, c in zip(inertia, u))))
        gyro = cross(w, tuple(i * c + m for i, c, m in zip(inertia, w, hw)))
        dq = tuple(0.5 * c for c in add(tuple(q[3] * c for c in w), cross(q[:3], w)) + (-dot(q[:3], w),))
        return dq + tuple((g - t - y_) / i for g, t, y_, i in zip(grav, torque, gyro, inertia)) + tuple(torque) + v + gravity(p)
    for _ in range(round(seconds / h)): y = rk4(f, y, h)
    n = math.sqrt(sum(c * c for c in y[:4])); return [c / n for c in y[:4]], list(y[4:7]), list(y[7:10])

def write(name, about, body):
    lines = [f' "about": {json.dumps(about)}']
    for key, group in body.items():
        cases = ',\n'.join('   ' + json.dumps(c) for c in group['cases'])
        head = ', '.join(f'{json.dumps(k)}: {json.dumps(v)}' for k, v in group.items() if k != 'cases')
        lines.append(f' {json.dumps(key)}: {{ {head}, "cases": [\n{cases}\n ]}}')
    with open(os.path.join(HERE, name), 'w', encoding='utf-8', newline='\n') as f: f.write('{\n' + ',\n'.join(lines) + '\n}\n')

HOUR = 3600
OWN_WORK = 'reference.py'
OOTK = 'ootk 8.4.0'
states = orbit([600, 660, 664, 666, 668, 672, 700, 1000, HOUR, 6 * HOUR, 24 * HOUR, 72 * HOUR])
SUN_AT = {EPOCH: (-0.05097112864713942, -0.9163006030201936, -0.39723437533686146), 1805500800000: (0.9998905462238237, -0.013583062677981579, -0.005864808650711082),
          1813536000000: (0.009886266125864445, 0.9174505395645922, 0.3977270033512023), 1830000000000: (0.1142812556616093, -0.9114892777218704, -0.395129208237595)}

def kepler_distance_au(ms):
    """Distance of the Sun from Kepler's equation with the Earth's orbit of 2000 (e 0.016709, mean anomaly 357.529 deg at J2000)."""
    m = math.radians(357.529 + 0.98560028 * (ms - 946728000000) / 86400000); e = 0.016709; x = m
    for _ in range(20): x = m + e * math.sin(x)
    return 1.0000010 * (1 - e * math.cos(x))
sun0 = tuple(c * AU * kepler_distance_au(EPOCH) for c in SUN_AT[EPOCH])

write('environment.json', 'Orbit, Earth, Sun, shadow and magnetic field. Format: ../README.md', {
    'orbit': {'source': OWN_WORK + ': J2 to J4 with a step of 2 s. The 10 s step of the craft is 2.6 m off after three days', 'tolerance': 0.005, 'velocityTolerance': 0.000005,
              'cases': [{'afterS': int(t), 'positionKm': list(y[:3]), 'velocityKmS': list(y[3:])} for t, y in states.items()]},
    'orbitAgainstOotk': {'source': OOTK + ': RungeKutta89Propagator with EGM-96 zonal terms to degree 4, which also moves the pole', 'tolerance': 0.1, 'cases': [
        {'afterS': 1 * HOUR, 'positionKm': [5790.058748471208, -955.7336307205504, -3606.8856908078264]}, {'afterS': 6 * HOUR, 'positionKm': [5723.832921275464, 3404.734085548957, 1735.8464315084839]},
        {'afterS': 24 * HOUR, 'positionKm': [-6711.806624675088, -730.2970900470898, 1339.0449380095306]}, {'afterS': 72 * HOUR, 'positionKm': [5266.152975868714, -2429.762084076075, -3716.713811541862]}]},
    'siderealTime': {'source': OWN_WORK + ': IAU 1982 in its form in seconds', 'tolerance': 0.00001, 'cases': [{'utcMs': t, 'deg': sidereal_deg(t)} for t in (946728000000, EPOCH, EPOCH + 12345678, 1830000000000)]},
    'geodetic': {'source': OWN_WORK + ': WGS 84 the other way round, from latitude, longitude and height', 'tolerance': 0.0000001, 'cases': [
        {'fixedKm': fixed(*g), 'latDeg': g[0], 'lonDeg': g[1], 'altKm': g[2]} for g in ((0, 0, 500), (45, -63.9, 510), (-51.6, 120, 480), (89, 30, 600), (12.5, 179.9, 0), (-89.9, -100, 520))]},
    'sunDirection': {'source': OOTK, 'toleranceDeg': 0.05, 'cases': [{'utcMs': t, 'direction': list(v)} for t, v in SUN_AT.items()]},
    'sunDistance': {'source': OWN_WORK + ": Kepler's equation; the Moon and planets move the Earth by less than the tolerance", 'tolerance': 0.0001, 'cases': [{'utcMs': t, 'au': kepler_distance_au(t)} for t in SUN_AT]},
    'sunlight': {'source': OWN_WORK + ': rays from 20,000 points of the solar disc past the WGS 84 ellipsoid', 'tolerance': 0.01, 'cases': [
        {'craftKm': list(states[t][:3]), 'sunKm': list(sun0), 'fraction': lit_fraction(states[t][:3], sun0)} for t in (600, 660, 664, 666, 668, 672, 700)]},
    'eclipse': {'source': OOTK + '. The change to each sun state (0 umbra, 1 penumbra, 2 sunlit)', 'toleranceS': 5, 'cases': [{'afterS': t, 'sun': s} for t, s in
        ((0, 0), (661, 1), (671, 2), (4279, 1), (4289, 0), (6347, 1), (6357, 2), (9966, 1), (9975, 0), (12033, 1), (12043, 2))]},
    'magneticField': {'source': 'ppigrf 2.2.0, IGRF-14. Geocentric latitude; field up, south and east', 'tolerance': 2.0, 'cases': [
        {'utcMs': t, 'latDeg': la, 'lonDeg': lo, 'radiusKm': r, 'fieldNt': b} for la, lo, r, t, b in (
            (0.0, 0.0, 6871.2, 1797638400000, [10858.496082702368, -21586.445169095197, -1600.8435630872475]), (45.0, -63.9, 6881.2, 1797897600000, [-37019.685806085836, -15204.323569771992, -4002.7082659616626]),
            (-51.6, 120.0, 6851.2, 1811808000000, [51073.56498575493, -7134.545741650805, -1891.3842123738982]), (80.0, 30.0, 6971.2, 1735689600000, [-43337.08707653971, -4361.269950628452, 1285.1866696070717]),
            (-25.0, -50.0, 6871.2, 1797638400000, [11427.058023259719, -13926.736932078828, -4374.881254638661]))]},
})

def gradient(deg, inertia, r):
    a = math.radians(deg); u = (math.sin(a), 0, math.cos(a)); k = 3 * 398600.4418 / r ** 3
    return [k * c for c in cross(u, tuple(i * c for i, c in zip(inertia, u)))]
areas = [0.03, 0.03, 0.03, 0.03, 0.01, 0.01]
balance = ((0.7 * 1361 * 0.03 + 2.5) / (0.8 * 5.670374419e-8 * sum(areas))) ** 0.25 - 273.15
write('thermal.json', "Heat from the Earth and the balance with sunlight. Format: ../README.md", {
    'earthView': {'source': OWN_WORK + ': added up over the visible disk of the Earth', 'tolerance': 0.001,
                  'cases': [{'distanceEarthRadii': h, 'angleDeg': d, 'share': earth_view(d, h)} for h in (1.05, 1.0785, 2.0) for d in (0, 30, 60, 80, 90, 100, 120, 180)]},
    'balance': {'source': 'Closed form: absorbed sunlight and electric heat equal the heat radiated by the whole body', 'tolerance': 0.5, 'cases': [
        {'change': {'thermal': {'faceToInsideWPerK': 20, 'insideToBatteryWPerK': 20}}, 'toSun': [1, 0, 0], 'sunlightWm2': 1361, 'insideW': 2, 'batteryW': 0.5, 'stepS': 0.5, 'steps': 400000, 'meanFaceC': balance}]},
})

GRAV = {'body': {'inertiaKgM2': [0.011, 0.009, 0.0044], 'residualDipoleAm2': [0, 0, 0]}}
def still(inertia=(0.01, 0.01, 0.01), axis=(0, 0, 1), rate=0): return {'body': {'inertiaKgM2': list(inertia), 'residualDipoleAm2': [0, 0, 0]}, 'tumble': {'axis': list(axis), 'rateDegS': rate}}
def free(name, change, inertia, axis, rate, seconds, torque=(0, 0, 0)):
    q, w, h = tumble(inertia, axis, rate, seconds, torque)
    step = {'runS': seconds, 'mode': 0, 'expect': {'attitude': q, 'rateRadS': w, 'wheelRpm': [m / 2.1e-6 * 30 / math.pi for m in h]}}
    if any(torque): step['wheelTorqueNm'] = list(torque)
    return {'name': name, 'source': OWN_WORK + ': integrated with a step of 0.05 s', 'change': change, 'steps': [step]}
def soc(w_s, capacity=20, start=80): return start - w_s / 3600 / capacity * 100
light = 1361 * 0.265 / kepler_distance_au(EPOCH) ** 2; s = SUN_AT[EPOCH]
panel = lambda sx, sy, sz: [max(0, sx) * 0.01207 * light, max(0, -sx) * 0.01207 * light, max(0, sy) * 0.01207 * light, max(0, -sy) * 0.01207 * light, 0, max(0, -sz) * 0.00604 * light]
sun_source = 'Closed form with the direction to the Sun of ' + OOTK
write('vehicle.json', 'How the body turns, and its power. Format: ../README.md', {
    'cases': {'tolerance': {'attitude': 0.0001, 'rateRadS': 0.000001, 'wheelRpm': 0.5, 'socPct': 0.001, 'loadW': 0.000001, 'generationW': 0.003, 'panelW': 0.003}, 'cases': [
        free('slow-tumble-in-the-gravity-gradient', {**GRAV, 'tumble': {'axis': [0.8, 0.6, 0], 'rateDegS': 0.5}}, (0.011, 0.009, 0.0044), (0.8, 0.6, 0), 0.5, 600),
        free('fast-spin-precesses', {**GRAV, 'tumble': {'axis': [0.2, 0, 1], 'rateDegS': 5}}, (0.011, 0.009, 0.0044), (0.2, 0, 1), 5, 60),
        free('wheels-turn-the-body', {**GRAV, 'tumble': {'axis': [0, 1, 0], 'rateDegS': 0.2}}, (0.011, 0.009, 0.0044), (0, 1, 0), 0.2, 60, (1e-5, -2e-5, 5e-6)),
        {'name': 'wheel-torque-has-a-limit-and-a-dead-wheel-gives-none', 'source': 'Closed form: 0.0002 N m for 5 s on 0.01 kg m^2', 'change': still(), 'steps': [
            {'wheelTorqueNm': [1, 0, 0], 'runS': 5, 'mode': 0, 'expect': {'rateRadS': [-0.1, 0, 0], 'wheelRpm': [0.001 / 2.1e-6 * 30 / math.pi, 0, 0]}},
            {'faults': [1], 'runS': 5, 'mode': 0, 'expect': {'rateRadS': [-0.1, 0, 0], 'wheelRpm': [0.001 / 2.1e-6 * 30 / math.pi, 0, 0]}}]},
        {'name': 'battery-in-the-dark', 'source': 'Closed form: energy used over capacity', 'steps': [
            {'runS': 480, 'mode': 0, 'expect': {'generationW': 0, 'loadW': 0.8, 'socPct': soc(0.8 * 480)}}, {'runS': 60, 'mode': 1, 'expect': {'loadW': 1.6, 'socPct': soc(0.8 * 480 + 1.6 * 60)}}]},
        {'name': 'power-leak', 'source': 'PROTOCOL.md, Simulated failures: 2.5 W', 'steps': [{'faults': [11], 'runS': 300, 'mode': 0, 'expect': {'loadW': 3.3, 'socPct': soc(3.3 * 300)}}]},
        {'name': 'half-a-battery', 'source': 'PROTOCOL.md, Simulated failures: half of the cells with their charge', 'steps': [{'faults': [10], 'runS': 0, 'mode': 0, 'expect': {'socPct': 80}}, {'runS': 480, 'mode': 0, 'expect': {'socPct': soc(0.8 * 480, 10)}}]},
        {'name': 'panels-of-a-body-at-rest', 'source': sun_source, 'change': still(), 'steps': [{'runS': 700, 'mode': 0, 'expect': {'panelW': panel(*s), 'generationW': sum(panel(*s))}}]},
        {'name': 'dead-panels', 'source': sun_source + '; half a turn about z brings +X and +Y into the light', 'change': still(rate=180 / 700), 'steps': [
            {'runS': 700, 'mode': 0, 'expect': {'panelW': panel(-s[0], -s[1], s[2])}}, {'faults': [5, 6], 'runS': 0, 'mode': 0, 'expect': {'panelW': [0, 0, 0, 0, 0, panel(*s)[5]]}}]},
    ]},
    'control': {'source': 'What the craft has to do: AGENTS.md of KLSAT and PROTOCOL.md, Pointing', 'cases': [
        {'name': 'finds-and-holds-the-sun', 'steps': [{'runS': 12600, 'mode': 1}, {'repeat': 20, 'runS': 300, 'mode': 1, 'whileLit': {'sunAngleDeg': 5}, 'atMost': {'rateDegS': 0.5}}]},
        {'name': 'turns-the-camera-to-the-earth', 'steps': [{'runS': 9000, 'mode': 1}, {'pointing': 2, 'runS': 3000, 'mode': 1}, {'repeat': 20, 'runS': 300, 'mode': 1, 'atMost': {'nadirAngleDeg': 5}}]},
        {'name': 'stops-a-fast-tumble', 'change': {'tumble': {'axis': [0.5, -0.7, 0.5], 'rateDegS': 8}}, 'steps': [{'runS': 21600, 'mode': 0, 'atMost': {'rateDegS': 1.5}}]}]},
})
