"""Saved finds and selected columns over HTTP, with the forms' own parameters."""

import re

from conftest import require_screen_login, require_sec_user

USERNAME = "sec.all.only"
PASSWORD = "SecAll1!!"
LIST_URL = "/apps/system/Security/UserAccount/UserAccountList"
FORM_LOCATION = (
    "component://tools/screen/System/Security/UserAccount/UserAccountList.xml.form_list$UserAccountList"
)


def login(http, base_url):
    """Login and return the session token in the saved find form of the page, as a browser sends it."""
    require_sec_user(base_url, USERNAME, PASSWORD)
    require_screen_login(http, base_url, USERNAME, PASSWORD)
    r = http.get(base_url + LIST_URL, timeout=20)
    assert r.status_code == 200
    form = re.search(r'<form[^>]*action="[^"]*/formSaveFind".*?</form>', r.text, re.S)
    assert form
    token = re.search(r'name="moquiSessionToken" value="([^"]+)"', form.group(0))
    assert token
    return token.group(1)


def test_find_is_saved_and_deleted(http, base_url, require_server):
    tok = login(http, base_url)
    data = {
        "moquiSessionToken": tok,
        "formLocation": FORM_LOCATION,
        "_findDescription": "HTTP saved find",
        "username": "sec.",
        "username_op": "begins",
    }
    r = http.post(base_url + LIST_URL + "/formSaveFind", data=data, timeout=20, allow_redirects=False)
    assert r.status_code == 302
    match = re.search(r"formListFindId=(\w+)", r.headers["Location"])
    assert match
    shown = http.get(base_url + LIST_URL, params={"formListFindId": match.group(1)}, timeout=20)
    assert shown.status_code == 200
    assert "HTTP saved find" in shown.text
    r = http.post(
        base_url + LIST_URL + "/formSaveFind",
        data={
            "moquiSessionToken": tok,
            "formLocation": FORM_LOCATION,
            "formListFindId": match.group(1),
            "DeleteFind": "Delete",
        },
        timeout=20,
        allow_redirects=False,
    )
    assert r.status_code == 302
    assert "HTTP saved find" not in http.get(base_url + LIST_URL, timeout=20).text


def test_columns_are_saved_and_reset(http, base_url, require_server):
    tok = login(http, base_url)
    url = base_url + LIST_URL + "/formSelectColumns"
    tree = '[{"id":"column_0","order":0,"children":[{"id":"username","order":0}]}]'
    common = {"moquiSessionToken": tok, "formLocation": FORM_LOCATION}
    r = http.post(url, data={**common, "SaveColumns": "Save", "columnsTree": tree}, timeout=20, allow_redirects=False)
    assert r.status_code == 302
    r = http.post(url, data={**common, "ResetColumns": "Reset"}, timeout=20, allow_redirects=False)
    assert r.status_code == 302


def test_saving_needs_the_session_token(http, base_url, require_server):
    login(http, base_url)
    data = {"formLocation": FORM_LOCATION, "_findDescription": "HTTP no token", "username": "sec."}
    r = http.post(base_url + LIST_URL + "/formSaveFind", data=data, timeout=20, allow_redirects=False)
    assert "formListFindId=" not in (r.headers.get("Location") or "")
    assert "HTTP no token" not in http.get(base_url + LIST_URL, timeout=20).text
