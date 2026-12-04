import json, pycountry, re
geo = json.load(open('../../app/src/main/assets/geocoding_data.json'))
ko = {c['code']: c['ko'] for c in geo['countries']}
en_geo = {c['code']: c['en'] for c in geo['countries']}
extra = {  # curated common names, English + Korean
 'GB': (['uk','britain','great britain','united kingdom','england','scotland','wales','northern ireland'][:4], ['영국','그레이트브리튼','브리튼']),
 'US': (['us','usa','america','united states','united states of america'], ['미국','미합중국','아메리카']),
 'KR': (['korea','south korea','republic of korea','rok'], ['한국','대한민국','남한']),
 'KP': (['north korea','dprk'], ['북한','조선']),
 'JP': (['japan'], ['일본']), 'CN': (['china','prc'], ['중국']), 'TW': (['taiwan'], ['대만','타이완']),
 'RU': (['russia'], ['러시아']), 'VN': (['vietnam','viet nam'], ['베트남']), 'LA': (['laos'], ['라오스']),
 'IR': (['iran'], ['이란']), 'SY': (['syria'], ['시리아']), 'BO': (['bolivia'], ['볼리비아']),
 'VE': (['venezuela'], ['베네수엘라']), 'TZ': (['tanzania'], ['탄자니아']), 'MD': (['moldova'], ['몰도바']),
 'CZ': (['czech republic','czechia'], ['체코']), 'NL': (['holland','netherlands'], ['네덜란드']),
 'AE': (['uae','emirates'], ['아랍에미리트','두바이국']) if False else (['uae','emirates'], ['아랍에미리트']),
 'PH': (['philippines'], ['필리핀']), 'NZ': (['new zealand'], ['뉴질랜드']), 'AU': (['australia'], ['호주','오스트레일리아']),
 'DE': (['germany'], ['독일']), 'FR': (['france'], ['프랑스']), 'IT': (['italy'], ['이탈리아','이태리']),
 'ES': (['spain'], ['스페인']), 'CH': (['switzerland'], ['스위스']), 'TR': (['turkey','turkiye'], ['튀르키예','터키']),
 'HK': (['hong kong'], ['홍콩']), 'MO': (['macau','macao'], ['마카오']), 'VA': (['vatican'], ['바티칸']),
 'BN': (['brunei'], ['브루나이']), 'CD': (['dr congo','drc'], ['콩고민주공화국']), 'CI': (["ivory coast"], ['코트디부아르']),
 'MK': (['north macedonia','macedonia'], ['북마케도니아']), 'PS': (['palestine'], ['팔레스타인']), 'FM': (['micronesia'], ['미크로네시아']),
}
out = {}
for c in pycountry.countries:
    a2, a3 = c.alpha_2, c.alpha_3
    names = []
    for n in [getattr(c,'common_name',None), c.name]:
        if n and ',' not in n and '(' not in n: names.append(n)
    e, k = extra.get(a2, ([], []))
    names += e
    kos = ([ko[a2]] if a2 in ko and ko[a2] != a2 else []) + k
    def dedup(xs):
        seen=[];
        for x in xs:
            x=x.strip()
            if x and x.lower() not in [s.lower() for s in seen]: seen.append(x)
        return seen
    out[a2] = {'a3': a3, 'en': dedup(names), 'ko': dedup(kos)}
out['XK'] = {'a3': 'XKX', 'en': ['Kosovo'], 'ko': ['코소보']}
# GB constituent countries by nearest GB city (GeoNames cities15000 admin1)
reg = {'ENG': ['England', '잉글랜드'], 'SCT': ['Scotland', '스코틀랜드'], 'WLS': ['Wales', '웨일스'], 'NIR': ['Northern Ireland', '북아일랜드']}
gb = []
for line in open('cities15000.txt', encoding='utf8'):
    f = line.split('\t')
    if f[8] == 'GB' and f[10] in reg: gb.append([round(float(f[4]),4), round(float(f[5]),4), f[10]])
missing = [c['code'] for c in geo['countries'] if c['code'] not in out]
print('countries', len(out), 'gb cities', len(gb), 'geo codes missing', missing)
json.dump({'source': 'ISO 3166 via pycountry ' + pycountry.__version__ if hasattr(pycountry,'__version__') else 'ISO 3166 via pycountry', 'countries': out,
           'gb_regions': reg, 'gb_cities': gb}, open('country_aliases.json','w'), ensure_ascii=False, separators=(',',':'))
print(out['GB'], out['US'], out['KR'], out['AD'])
