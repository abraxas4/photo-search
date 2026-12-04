# Country aliases table

`build.py` makes `app/src/main/assets/country_aliases.json` (bundled, used offline by `location/CountryAliases.kt`):

- ISO 3166-1 alpha-2 / alpha-3 codes and English short names from [pycountry](https://pypi.org/project/pycountry/) (ISO 3166 data),
- Korean names from the app's `geocoding_data.json`, plus a small hand-written list of common names (uk, britain, usa, america, 대한민국, 미합중국, ...),
- UK cities with their constituent country (England / Scotland / Wales / Northern Ireland) from GeoNames `cities15000` (CC BY 4.0).

```
pip install pycountry
curl -O https://download.geonames.org/export/dump/cities15000.zip && unzip cities15000.zip
python build.py   # then copy country_aliases.json to app/src/main/assets/
```

Bump `CountryAliases.TABLE_VERSION` when the table changes, so already indexed photos get the new aliases (no re-index).
