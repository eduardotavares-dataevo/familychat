import importlib
import json
import os
import tempfile
import threading
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from pathlib import Path

import server
import vault as vault_mod

class FamilyChatTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self._saved_env={k:os.environ.get(k) for k in ("FAMILYCHAT_MASTER_KEY","FAMILYCHAT_MASTER_KEY_FILE","FAMILYCHAT_REQUIRE_VAULT")}
        os.environ.pop("FAMILYCHAT_MASTER_KEY",None)
        os.environ.pop("FAMILYCHAT_REQUIRE_VAULT",None)
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"]=str(Path(self.tmp.name)/"no-vault.key")
        server.close_vault()
        server.DB=Path(self.tmp.name)/"chat.sqlite"
        self.original_apk=server.APK
        server.APK=Path(self.tmp.name)/"familychat.apk"
        server.LIMITS.clear()
        server.TYPING.clear()
        server.init()
        self.http=server.Server(("127.0.0.1",0),server.Handler)
        self.thread=threading.Thread(target=self.http.serve_forever,daemon=True)
        self.thread.start()
        self.url="http://127.0.0.1:"+str(self.http.server_port)
    def tearDown(self):
        self.http.shutdown(); self.http.server_close(); self.thread.join()
        server.close_vault()
        for k,v in self._saved_env.items():
            if v is None: os.environ.pop(k,None)
            else: os.environ[k]=v
        server.APK=self.original_apk; self.tmp.cleanup()
    def call(self,path,data=None,token=None):
        headers={}
        if token: headers["Authorization"]="Bearer "+token
        if data is not None: headers["Content-Type"]="application/json"
        req=Request(self.url+path,data=None if data is None else json.dumps(data).encode(),headers=headers)
        try:
            with urlopen(req,timeout=30) as r: return r.status,json.load(r)
        except HTTPError as e: return e.code,json.load(e)
    def account(self,mail,name):
        with server.db() as c:
            c.execute("INSERT INTO invites VALUES(?,?,?)",(mail,server.digest("invitation-secret"),server.now()+3600))
        status,r=self.call("/v1/register",{"email":mail,"name":name,"password":"test-password-123","invite":"invitation-secret"})
        self.assertEqual(status,200)
        return r["uid"],r["token"]
    def test_private_messages_and_receipts(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        self.assertEqual(self.call("/v1/people")[0],401)
        self.assertEqual(self.call("/v1/register",{"email":"other@example.com","password":"test-password-123","name":"Other","invite":"wrong"})[0],403)
        payload={"target":b,"body":"private","important":True,"client_id":"test-message-001"}
        status,r=self.call("/v1/send",payload,ta)
        self.assertEqual(status,200); mid=r["id"]
        self.assertEqual(self.call("/v1/send",payload,ta)[1]["id"],mid)
        self.assertEqual(self.call("/v1/history",{"target":a},tc)[1]["messages"],[])
        self.assertEqual(self.call("/v1/history",{"target":b},tc)[1]["messages"],[])
        self.assertEqual(self.call("/v1/events?after=0",token=tb)[1]["events"][0]["id"],mid)
        self.assertEqual(self.call("/v1/ack",{"ids":[mid],"seen":True},tc)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["seen"],0)
        self.assertEqual(self.call("/v1/ack",{"ids":[mid],"seen":True},tb)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["seen"],1)
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"ok","reply":mid,"client_id":"test-message-002"},tc)[0],403)
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"ok","reply":mid,"client_id":"test-message-003"},tb)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["replied"],1)
        self.assertEqual(self.call("/v1/logout",{},tb)[0],200)
        self.assertEqual(self.call("/v1/people",token=tb)[0],401)

    def test_unread_badge_is_account_scoped_and_clears_after_read(self):
        a,ta=self.account("badge-a@example.com","A")
        b,tb=self.account("badge-b@example.com","B")
        c,tc=self.account("badge-c@example.com","C")
        self.assertEqual(self.call("/v1/unread")[0],401)
        direct=self.call("/v1/send",{"target":b,"body":"direct","client_id":"badge-direct-001"},ta)[1]["id"]
        group=self.call("/v1/send",{"target":0,"body":"group","client_id":"badge-group-001"},ta)[1]["id"]
        self.assertEqual(self.call("/v1/unread",token=ta)[1],{"unread":0})
        self.assertEqual(self.call("/v1/unread",token=tb)[1],{"unread":2})
        self.assertEqual(self.call("/v1/unread",token=tc)[1],{"unread":1})
        self.assertEqual(self.call("/v1/conversations",token=tb)[1]["unread"],2)
        self.assertEqual(self.call("/v1/ack",{"ids":[direct],"seen":True},tc)[1]["unread"],1)
        self.assertEqual(self.call("/v1/ack",{"ids":[direct],"seen":False},tb)[1]["unread"],2)
        self.assertEqual(self.call("/v1/ack",{"ids":[direct],"seen":True},tb)[1]["unread"],1)
        self.assertEqual(self.call("/v1/ack",{"ids":[group],"seen":True},tb)[1]["unread"],0)
        self.assertEqual(self.call("/v1/unread",token=tc)[1],{"unread":1})

    def test_pwa_assets_and_web_session(self):
        for path,ctype in [("/","text/html"),("/app/","text/html"),("/app/manifest.webmanifest","application/manifest+json"),("/app/sw.js","text/javascript"),("/app/app.js","text/javascript"),("/app/style.css","text/css"),("/app/icon-180.png","image/png"),("/app/icon-192.png","image/png"),("/app/icon-512.png","image/png")]:
            with urlopen(self.url+path) as r:
                self.assertEqual(r.status,200)
                self.assertIn(ctype,r.headers['Content-Type'])
                self.assertEqual(r.headers['Cache-Control'],'no-store')
                self.assertIn("script-src 'self'",r.headers['Content-Security-Policy'])
                self.assertTrue(r.read())
        with urlopen(self.url+'/app/manifest.webmanifest') as r:
            manifest=json.load(r)
            self.assertEqual(manifest['display'],'standalone')
            self.assertEqual(manifest['start_url'],'/app/')
        a,ta=self.account('web@example.com','Web')
        b,tb=self.account('android@example.com','Android')
        headers={'Content-Type':'application/json','X-FamilyChat-Web':'1','Sec-Fetch-Site':'same-origin'}
        def web(path,data=None,extra=None):
            req=Request(self.url+path,data=None if data is None else json.dumps(data).encode(),headers={**headers,**(extra or {})})
            try:
                with urlopen(req) as r: return r.status,json.load(r),r.headers
            except HTTPError as r: return r.code,json.load(r),r.headers
        status,result,h=web('/v1/login',{'email':'web@example.com','password':'test-password-123'})
        self.assertEqual(status,200)
        self.assertNotIn('token',result)
        cookie=h['Set-Cookie']
        for flag in ('HttpOnly','Secure','SameSite=Strict','Path=/v1'):
            self.assertIn(flag,cookie)
        headers['Cookie']=cookie.split(';')[0]
        self.assertEqual(web('/v1/me')[1]['uid'],a)
        self.assertEqual(web('/v1/me',extra={'Sec-Fetch-Site':'cross-site'})[0],403)
        self.assertEqual(web('/v1/me',extra={'X-FamilyChat-Web':'0'})[0],401)
        self.assertEqual(web('/v1/send',{'target':b,'body':'Oi do iPhone','client_id':'web-message-001'})[0],200)
        self.assertEqual(self.call('/v1/history',{'target':a},tb)[1]['messages'][0]['body'],'Oi do iPhone')
        self.assertEqual(web('/v1/logout',{})[0],200)
        self.assertEqual(web('/v1/me')[0],401)

    def test_push_subscription_isolation_and_revocation(self):
        import base64
        from unittest.mock import patch
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        endpoint="https://web.push.apple.com/Qexample"
        keys={"p256dh":base64.urlsafe_b64encode(b"\x04"+b"a"*64).decode().rstrip("="),"auth":base64.urlsafe_b64encode(b"b"*16).decode().rstrip("=")}
        def web(path,data,token,uid=None):
            headers={"Authorization":"Bearer "+token,"X-FamilyChat-Web":"1","Content-Type":"application/json"}
            if uid is not None: headers["X-FamilyChat-Uid"]=str(uid)
            req=Request(self.url+path,data=json.dumps(data).encode() if data is not None else None,headers=headers)
            try:
                with urlopen(req) as r: return r.status,json.load(r)
            except HTTPError as r: return r.code,json.load(r)
        for bad in ("http://web.push.apple.com/abc","https://web.push.apple.com.evil.test/abc","https://127.0.0.1/abc","https://web.push.apple.com:8443/abc","https://user@web.push.apple.com/abc"):
            self.assertEqual(web("/v1/push/subscribe",{"endpoint":bad,"keys":keys},ta)[0],400)
        self.assertEqual(web("/v1/push/subscribe",{"endpoint":endpoint,"keys":keys},ta,b)[0],401)
        self.assertEqual(web("/v1/push/subscribe",{"endpoint":endpoint,"keys":keys},ta,a)[0],200)
        self.assertEqual(web("/v1/push/unsubscribe",{"endpoint":endpoint},tb,b)[0],200)
        with server.db() as c: self.assertEqual(c.execute("SELECT session FROM push_subscriptions").fetchone()[0],server.digest(ta))
        self.assertEqual(self.call("/v1/logout",{},ta)[0],200)
        with server.db() as c: self.assertEqual(c.execute("SELECT COUNT(*) FROM push_subscriptions").fetchone()[0],0)

    def test_idempotent_retry_after_recipient_block_and_conflicting_payload(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        with server.db() as db: db.execute("INSERT INTO administrators VALUES(?)",(a,))
        payload={"target":b,"body":"Mensagem original","client_id":"retry-message-123"}
        status,r=self.call("/v1/send",payload,ta)
        self.assertEqual(status,200)
        mid=r["id"]
        self.assertEqual(self.call("/v1/admin/member",{"id":b,"disabled":True},ta)[0],200)
        self.assertEqual(self.call("/v1/send",payload,ta),(200,{"id":mid}))
        self.assertEqual(self.call("/v1/send",dict(payload,body="Outra mensagem"),ta)[0],409)
        self.assertEqual(self.call("/v1/send",dict(payload,target=0),ta)[0],409)
        self.assertEqual(self.call("/v1/send",dict(payload,client_id="new-message-123"),ta)[0],404)
        self.assertEqual(len(self.call("/v1/history",{"target":b},ta)[1]["messages"]),1)

    def test_distribution_manifest_and_malformed_unicode(self):
        import hashlib
        status,r=self.call("/v1/version")
        self.assertEqual(status,200)
        self.assertFalse(r["apk_available"])
        fake=b"test-only distribution artifact"
        server.APK.write_bytes(fake)
        status,r=self.call("/v1/version")
        self.assertEqual(status,200)
        self.assertEqual(r["version"],server.VERSION)
        self.assertEqual(r["version_code"],server.VERSION_CODE)
        self.assertEqual(r["apk_size"],len(fake))
        self.assertEqual(r["apk_sha256"],hashlib.sha256(fake).hexdigest())
        with urlopen(self.url+"/download/familychat.apk") as response:
            self.assertEqual(response.read(),fake)
            self.assertIn(server.VERSION,response.headers["Content-Disposition"])
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"\ud800","client_id":"bad-unicode-123"},ta)[0],400)

    def test_revoked_session_cannot_ack_or_read(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        b2=self.call("/v1/login",{"email":"b@example.com","password":"test-password-123"})[1]["token"]
        mid=self.call("/v1/send",{"target":b,"body":"private","client_id":"revocation-test-123"},ta)[1]["id"]
        self.assertEqual(self.call("/v1/sessions/revoke-others",{},b2)[0],200)
        self.assertEqual(self.call("/v1/ack",{"ids":[mid],"seen":True},tb)[0],401)
        self.assertEqual(self.call("/v1/events?after=0",token=tb)[0],401)
        self.assertEqual(self.call("/v1/history",{"target":a},tb)[0],401)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["seen"],0)

    def test_pending_reply_requires_actual_send(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        def send(token,target,client,urgent=False,reply=None):
            status,data=self.call("/v1/send",{"target":target,"body":"Mensagem","client_id":client,"important":urgent,"reply":reply},token)
            self.assertEqual(status,200)
            return data["id"]
        def pending(token):
            status,data=self.call("/v1/pending-replies",token=token)
            self.assertEqual(status,200)
            return [row["id"] for row in data["pending"]]
        direct=send(ta,b,"request-direct-01",True)
        group=send(ta,0,"request-group-01",True)
        self.assertEqual(pending(tb),[group,direct])
        self.assertEqual(pending(tc),[group])
        self.assertEqual(self.call("/v1/pending-replies")[0],401)
        self.call("/v1/ack",{"ids":[direct,group],"seen":True},tb)
        self.assertEqual(pending(tb),[group,direct])
        send(tb,c,"reply-other-chat")
        self.assertEqual(pending(tb),[group,direct])
        send(tb,a,"unrelated-direct")
        self.assertEqual(pending(tb),[group,direct])
        send(tb,a,"reply-direct-01",reply=direct)
        self.assertEqual(pending(tb),[group])
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["replied"],1)
        send(tb,0,"reply-group-01",reply=group)
        self.assertEqual(pending(tb),[])
        self.assertEqual(pending(tc),[group])
        with server.db() as db: db.execute("UPDATE messages SET created=? WHERE id=?",(server.now()-86401,group))
        self.assertEqual(pending(tc),[])

    def test_search_respects_membership_and_unicode(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Atenção, família!","client_id":"search-direct-1"},ta)[0],200)
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"Segredo antigo","client_id":"search-group-1"},ta)[0],200)
        d,td=self.account("d@example.com","D")
        for token,target in ((ta,b),(tb,a)):
            status,r=self.call("/v1/search",{"target":target,"query":"ATENÇÃO"},token)
            self.assertEqual(status,200)
            self.assertEqual(len(r["messages"]),1)
        self.assertEqual(self.call("/v1/search",{"target":a,"query":"atenção"},tc)[1]["messages"],[])
        self.assertEqual(self.call("/v1/search",{"target":0,"query":"Segredo"},td)[1]["messages"],[])
        self.assertEqual(self.call("/v1/search",{"target":a,"query":""},tb)[0],400)
        self.assertEqual(self.call("/v1/search",{"target":a,"query":"%' OR 1=1 --"},tb)[1]["messages"],[])
        self.assertEqual(self.call("/v1/search",{"target":b,"query":"atenção"})[0],401)

    def test_search_result_history_anchor_includes_old_message_and_context(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        with server.db() as db:
            ids=[]
            for i in range(180):
                mid=db.execute("INSERT INTO messages(sender,target,body,important,created,client_id) VALUES(?,?,?,?,?,?)",
                    (a,b,"termo antigo" if i==60 else str(i),0,server.now(),f"anchor-{i}")).lastrowid
                db.execute("INSERT INTO receipts(mid,uid) VALUES(?,?)",(mid,b))
                ids.append(mid)
            private=db.execute("INSERT INTO messages(sender,target,body,important,created,client_id) VALUES(?,?,?,?,?,?)",
                (a,c,"private",0,server.now(),"other-chat")).lastrowid
        anchor=ids[60]
        self.assertNotIn(anchor,[m["id"] for m in self.call("/v1/history",{"target":a},tb)[1]["messages"]])
        self.assertEqual(self.call("/v1/search",{"target":a,"query":"termo antigo"},tb)[1]["messages"][0]["id"],anchor)
        for token,target in ((ta,b),(tb,a)):
            status,data=self.call("/v1/history",{"target":target,"anchor":anchor},token)
            self.assertEqual(status,200)
            self.assertEqual([m["id"] for m in data["messages"]],ids[11:111])
        self.assertEqual(self.call("/v1/history",{"target":a,"anchor":anchor},tc)[0],404)
        self.assertEqual(self.call("/v1/history",{"target":b,"anchor":private},ta)[0],404)
        self.assertEqual(self.call("/v1/history",{"target":a,"anchor":0},tb)[0],400)
        self.assertEqual([m["id"] for m in self.call("/v1/history",{"target":a,"anchor":ids[-1]},tb)[1]["messages"]],ids[-50:])
        self.assertEqual([m["id"] for m in self.call("/v1/history",{"target":a,"anchor":ids[0]},tb)[1]["messages"]],ids[:51])
        group=self.call("/v1/send",{"target":0,"body":"grupo antigo","client_id":"group-anchor"},ta)[1]["id"]
        d,td=self.account("d@example.com","D")
        self.assertEqual(self.call("/v1/history",{"target":0,"anchor":group},td)[0],404)
        self.assertEqual(self.call("/v1/history",{"target":0,"anchor":group},tb)[1]["messages"][0]["id"],group)

    def test_recovery_and_session_revocation(self):
        a,ta=self.account("a@example.com","Admin")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        with server.db() as db: db.execute("INSERT INTO administrators VALUES(?)",(a,))
        credentials={"email":"b@example.com","password":"test-password-123"}
        tb2=self.call("/v1/login",credentials)[1]["token"]
        self.assertEqual(self.call("/v1/sessions/revoke-others",{},tb)[0],200)
        self.assertEqual(self.call("/v1/me",token=tb2)[0],401)
        self.assertEqual(self.call("/v1/me",token=tb)[0],200)
        self.assertEqual(self.call("/v1/admin/recovery",{"id":b},tc)[0],403)
        self.assertEqual(self.call("/v1/admin/recovery",{"id":a},ta)[0],403)
        first=self.call("/v1/admin/recovery",{"id":b},ta)[1]["code"]
        second=self.call("/v1/admin/recovery",{"id":b},ta)[1]["code"]
        reset={"email":"b@example.com","code":first,"password":"new-password-456"}
        self.assertEqual(self.call("/v1/recover",reset)[0],403)
        reset["code"]=second
        self.assertEqual(self.call("/v1/recover",reset)[0],200)
        self.assertEqual(self.call("/v1/recover",reset)[0],403)
        self.assertEqual(self.call("/v1/me",token=tb)[0],401)
        self.assertEqual(self.call("/v1/login",credentials)[0],401)
        credentials["password"]="new-password-456"
        tb3=self.call("/v1/login",credentials)[1]["token"]
        self.assertEqual(self.call("/v1/password",{"current":"wrong","password":"another-password"},tb3)[0],403)
        self.assertEqual(self.call("/v1/password",{"current":"new-password-456","password":"another-password"},tb3)[0],200)
        self.assertEqual(self.call("/v1/me",token=tb3)[0],200)

    def test_backup_restores_real_records_without_touching_source(self):
        from backup import verified_backup
        import sqlite3
        from contextlib import closing
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Persistência","client_id":"backup-test-1"},ta)[0],200)
        folder=Path(self.tmp.name)/"snapshots"
        snapshot=verified_backup(server.DB,folder,retention=2)
        with closing(sqlite3.connect(snapshot)) as db:
            self.assertEqual(db.execute("SELECT body FROM messages").fetchone()[0],"Persistência")
            self.assertEqual(db.execute("SELECT COUNT(*) FROM accounts").fetchone()[0],2)
        self.assertEqual(snapshot.stat().st_mode & 0o777,0o600)
        verified_backup(server.DB,folder,retention=2)
        verified_backup(server.DB,folder,retention=2)
        self.assertEqual(len(list(folder.glob("familychat-*.sqlite3"))),2)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["body"],"Persistência")

    def test_request_center_and_quick_reply(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        def request(target,client):
            status,data=self.call("/v1/send",{"target":target,"body":"Pedido","client_id":client,"important":True},ta)
            self.assertEqual(status,200)
            return data["id"]
        first=request(b,"request-one")
        second=request(b,"request-two")
        group=request(0,"request-group")
        self.assertEqual(self.call("/v1/reply-requests")[0],401)
        def center(token):
            status,data=self.call("/v1/reply-requests",token=token)
            self.assertEqual(status,200)
            return data
        self.assertEqual({r["id"] for r in center(tc)["received"]},{group})
        self.assertEqual(center(tc)["sent"],[])
        self.assertEqual(len(center(ta)["sent"]),4)
        self.assertTrue(all(r["recipient_id"]==b for r in center(tb)["received"]))
        quick={"target":a,"body":"Estou bem 👍","client_id":"quick-reply-test","reply":first,"quick_reply":True}
        self.assertEqual(self.call("/v1/send",quick,tc)[0],403)
        status,data=self.call("/v1/send",quick,tb)
        self.assertEqual(status,200)
        self.assertEqual(self.call("/v1/send",quick,tb)[1]["id"],data["id"])
        self.assertEqual(self.call("/v1/send",dict(quick,client_id="other-quick-id"),tb)[0],409)
        self.assertEqual(self.call("/v1/send",dict(quick,client_id="invalid-quick-id",reply=second,body="invalid"),tb)[0],400)
        self.assertEqual({r["id"] for r in self.call("/v1/pending-replies",token=tb)[1]["pending"]},{second,group})
        group_quick=dict(quick,target=0,reply=group,client_id="group-quick-reply")
        self.assertEqual(self.call("/v1/send",group_quick,tb)[0],200)
        group_rows=[r for r in center(ta)["sent"] if r["id"]==group]
        self.assertEqual({r["recipient_id"]:bool(r["replied"]) for r in group_rows},{b:True,c:False})
        self.assertEqual({r["id"] for r in self.call("/v1/pending-replies",token=tc)[1]["pending"]},{group})
        d,td=self.account("d@example.com","D")
        self.assertEqual(center(td)["received"],[])
        self.assertEqual(self.call("/v1/send",dict(group_quick,client_id="second-group-reply",reply=group),tc)[0],200)
        history=self.call("/v1/history",{"target":0},td)[1]["messages"]
        self.assertTrue(history)
        self.assertTrue(all(r["reply_preview"] is None for r in history))

    def test_admin_invites_and_members(self):
        with server.db() as c:
            initial=server.make_invite(c,"owner@example.com","Responsável",admin=True)
        def register(mail,code):
            return self.call("/v1/register",{"email":mail,"name":"Pessoa","password":"test-password-123","invite":code})
        status,owner=register("owner@example.com",initial["code"])
        self.assertEqual(status,200)
        admin=owner["token"]
        _,member=self.account("member@example.com","Member")
        self.assertEqual(self.call("/v1/me",token=admin)[1]["admin"],True)
        self.assertEqual(self.call("/v1/me",token=member)[1]["admin"],False)
        self.assertEqual(self.call("/v1/admin/family",token=member)[0],403)
        form={"email":"child@example.com","name":"Filho"}
        self.assertEqual(self.call("/v1/admin/invite",form,member)[0],403)
        self.assertEqual(self.call("/v1/admin/family")[0],401)
        status,first=self.call("/v1/admin/invite",form,admin)
        self.assertEqual(status,200)
        listed=self.call("/v1/admin/family",token=admin)[1]["invites"][0]
        self.assertEqual(listed["name"],"Filho")
        self.assertNotIn("digest",listed)
        self.assertNotIn("code",listed)
        self.assertEqual(register("other@example.com",first["code"])[0],403)
        status,renewed=self.call("/v1/admin/invite",form,admin)
        self.assertEqual(status,200)
        self.assertNotEqual(first["code"],renewed["code"])
        self.assertEqual(register("child@example.com",first["code"])[0],403)
        self.assertEqual(self.call("/v1/admin/cancel",{"email":form["email"]},admin)[0],200)
        self.assertEqual(register("child@example.com",renewed["code"])[0],403)
        _,final=self.call("/v1/admin/invite",form,admin)
        status,child=register("child@example.com",final["code"])
        self.assertEqual(status,200)
        self.assertEqual(self.call("/v1/me",token=child["token"])[1]["admin"],False)
        self.assertEqual(register("child@example.com",final["code"])[0],403)
        self.assertEqual(self.call("/v1/admin/invite",form,admin)[0],409)
        self.assertEqual(self.call("/v1/admin/member",{"id":owner["uid"],"disabled":True},admin)[0],403)
        self.assertEqual(self.call("/v1/admin/member",{"id":child["uid"],"disabled":True},member)[0],403)
        self.assertEqual(self.call("/v1/admin/member",{"id":child["uid"],"disabled":True},admin)[0],200)
        self.assertEqual(self.call("/v1/people",token=child["token"])[0],401)
        self.assertEqual(self.call("/v1/login",{"email":form["email"],"password":"test-password-123"})[0],401)
        self.assertNotIn(child["uid"],[p["id"] for p in self.call("/v1/people",token=admin)[1]["people"]])
        self.assertEqual(self.call("/v1/admin/member",{"id":child["uid"],"disabled":False},admin)[0],200)
        self.assertEqual(self.call("/v1/login",{"email":form["email"],"password":"test-password-123"})[0],200)

    def test_private_media(self):
        import base64
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        jpeg=b"\xff\xd8\xfftest\xff\xd9"
        encoded=base64.b64encode(jpeg).decode()
        payload={"target":b,"body":"mídia","client_id":"media-message-001","media_kind":"image","media":encoded}
        status,r=self.call("/v1/send",payload,ta)
        self.assertEqual(status,200)
        mid=r["id"]
        self.assertEqual(self.call("/v1/send",payload,ta)[1]["id"],mid)
        self.assertEqual(self.call("/v1/history",{"target":a},tb)[1]["messages"][0]["media_kind"],"image")
        self.assertEqual(self.call("/v1/media",{"id":mid},tb)[1]["data"],encoded)
        self.assertEqual(self.call("/v1/media",{"id":mid},ta)[0],200)
        self.assertEqual(self.call("/v1/media",{"id":mid},tc)[0],404)
        self.assertEqual(self.call("/v1/media",{"id":mid})[0],401)
        self.assertEqual(self.call("/v1/send",dict(payload,client_id="media-invalid-001",media="invalid"),ta)[0],400)
        audio=base64.b64encode(b"\x00\x00\x00\x18ftypM4A test").decode()
        status,r=self.call("/v1/send",dict(payload,client_id="media-audio-001",media_kind="audio",media=audio),ta)
        self.assertEqual(status,200)
        self.assertEqual(self.call("/v1/media",{"id":r["id"]},tb)[1]["kind"],"audio")
        self.assertEqual(self.call("/v1/send",dict(payload,client_id="media-large-001",media=base64.b64encode(b"x"*1048577).decode()),ta)[0],413)

    def test_conversation_list(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        c,tc=self.account("c@example.com","C")
        def listing(token):
            status,body=self.call("/v1/conversations",token=token)
            self.assertEqual(status,200)
            return body["conversations"]
        self.assertEqual(self.call("/v1/conversations")[0],401)
        self.assertEqual([r["id"] for r in listing(ta)],[0,b,c])
        status,msg=self.call("/v1/send",{"target":b,"body":"private","client_id":"conversation-001"},ta)
        self.assertEqual(status,200)
        rows=listing(tb)
        self.assertEqual(rows[0]["id"],a)
        self.assertEqual(rows[0]["last"]["body"],"private")
        self.assertEqual(rows[0]["unread"],1)
        self.assertTrue(all(r["last"] is None for r in listing(tc)))
        self.call("/v1/ack",{"ids":[msg["id"]],"seen":True},tb)
        self.assertEqual(listing(tb)[0]["unread"],0)
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"Group","client_id":"conversation-002"},ta)[0],200)
        self.assertEqual(listing(tb)[0]["id"],0)
        self.assertEqual(listing(tb)[0]["unread"],1)
        d,td=self.account("d@example.com","D")
        self.assertTrue(all(r["last"] is None for r in listing(td)))

    def test_group_and_login(self):
        a,ta=self.account("a@example.com","A")
        b,tb=self.account("b@example.com","B")
        self.assertEqual(self.call("/v1/login",{"email":"a@example.com","password":"wrong"})[0],401)
        self.assertEqual(self.call("/v1/login",{"email":"a@example.com","password":"test-password-123"})[0],200)
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"Family","client_id":"group-message-001"},ta)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":0},tb)[1]["messages"][0]["body"],"Family")
        c,tc=self.account("c@example.com","C")
        self.assertEqual(self.call("/v1/history",{"target":0},tc)[1]["messages"],[])

    def test_image_captions_compatibility_search_and_previews(self):
        import base64
        a,ta=self.account("cap-a@example.com","A")
        b,tb=self.account("cap-b@example.com","B")
        c,tc=self.account("cap-c@example.com","C")
        jpeg=base64.b64encode(b"\xff\xd8\xfftest-caption\xff\xd9").decode()
        audio=base64.b64encode(b"\x00\x00\x00\x18ftypM4A test").decode()

        # 1.1.0 image with optional caption and idempotent retry / conflict
        with_cap={"target":b,"body":"","caption":"  Almoço de domingo  ","client_id":"cap-img-001","media_kind":"image","media":jpeg}
        status,r=self.call("/v1/send",with_cap,ta)
        self.assertEqual(status,200)
        mid=r["id"]
        self.assertEqual(self.call("/v1/send",with_cap,ta),(200,{"id":mid}))
        self.assertEqual(self.call("/v1/send",dict(with_cap,caption="Almoço de domingo"),ta),(200,{"id":mid}))
        self.assertEqual(self.call("/v1/send",dict(with_cap,caption="Outra legenda"),ta)[0],409)

        # Conversation list returns media_kind == "image" and caption in last.body
        convs=self.call("/v1/conversations",token=tb)[1]["conversations"]
        direct=next(item for item in convs if item["id"]==a)
        self.assertEqual(direct["last"]["media_kind"],"image")
        self.assertEqual(direct["last"]["body"],"Almoço de domingo")

        # Search finds image by caption and respects access isolation
        found=self.call("/v1/search",{"target":a,"query":"ALMOÇO"},tb)[1]["messages"]
        self.assertEqual([m["id"] for m in found],[mid])
        self.assertEqual(found[0]["media_kind"],"image")
        self.assertEqual(self.call("/v1/search",{"target":a,"query":"Almoço"},tc)[1]["messages"],[])

        # Reply preview prefixes "📷 " when citing captioned photo
        status,rep=self.call("/v1/send",{"target":a,"body":"Que delícia!","reply":mid,"client_id":"cap-rep-001"},tb)
        self.assertEqual(status,200)
        hist=self.call("/v1/history",{"target":b},ta)[1]["messages"]
        reply_msg=next(m for m in hist if m["id"]==rep["id"])
        self.assertEqual(reply_msg["reply_preview"],"📷 Almoço de domingo")

        # 1.1.0 image with empty caption falls back to "📷 Imagem"
        no_cap={"target":b,"body":"","caption":"   ","client_id":"cap-img-002","media_kind":"image","media":jpeg}
        status,r2=self.call("/v1/send",no_cap,ta)
        self.assertEqual(status,200)
        hist=self.call("/v1/history",{"target":a},tb)[1]["messages"]
        msg2=next(m for m in hist if m["id"]==r2["id"])
        self.assertEqual(msg2["body"],"📷 Imagem")
        status,rep2=self.call("/v1/send",{"target":a,"body":"Legal","reply":r2["id"],"client_id":"cap-rep-002"},tb)
        self.assertEqual(status,200)
        hist=self.call("/v1/history",{"target":b},ta)[1]["messages"]
        self.assertEqual(next(m for m in hist if m["id"]==rep2["id"])["reply_preview"],"📷 Imagem")

        # 1.0.6 legacy compatibility (body="mídia" -> "📷 Imagem" + idempotent retry)
        legacy={"target":b,"body":"mídia","client_id":"cap-legacy-001","media_kind":"image","media":jpeg}
        status,r3=self.call("/v1/send",legacy,ta)
        self.assertEqual(status,200)
        self.assertEqual(self.call("/v1/send",legacy,ta),(200,{"id":r3["id"]}))
        self.assertEqual(self.call("/v1/send",dict(legacy,body="📷 Imagem"),ta),(200,{"id":r3["id"]}))
        hist=self.call("/v1/history",{"target":a},tb)[1]["messages"]
        self.assertEqual(next(m for m in hist if m["id"]==r3["id"])["body"],"📷 Imagem")

        # Validation: caption > 4000 chars, non-string caption, caption on audio
        self.assertEqual(self.call("/v1/send",dict(with_cap,client_id="cap-long-001",caption="a"*4001),ta)[0],400)
        self.assertEqual(self.call("/v1/send",dict(with_cap,client_id="cap-type-001",caption=123),ta)[0],400)
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"","caption":"texto","client_id":"cap-aud-001","media_kind":"audio","media":audio},ta)[0],400)
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"","caption":123,"client_id":"cap-aud-002","media_kind":"audio","media":audio},ta)[0],400)
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"","caption":"","client_id":"cap-aud-003","media_kind":"audio","media":audio},ta)[0],200)

    def test_reactions_allowlist_toggle_ordering_and_access(self):
        a,ta=self.account("rx-a@example.com","Ana")
        b,tb=self.account("rx-b@example.com","Bruno")
        c,tc=self.account("rx-c@example.com","Carla")
        mid=self.call("/v1/send",{"target":b,"body":"Oi","client_id":"rx-msg-001"},ta)[1]["id"]
        # Non-participant gets 404; invalid emoji gets 400
        self.assertEqual(self.call("/v1/react",{"id":mid,"emoji":"👍"},tc)[0],404)
        self.assertEqual(self.call("/v1/react",{"id":mid,"emoji":"🔥"},tb)[0],400)
        self.assertEqual(self.call("/v1/react",{"id":mid,"emoji":123},tb)[0],400)
        # Normalization of U+2764 without VS16 -> ❤️
        st,r=self.call("/v1/react",{"id":mid,"emoji":"\u2764"},tb)
        self.assertEqual(st,200)
        self.assertEqual(r["reactions"],[{"emoji":"❤️","count":1,"mine":True,"names":["Bruno"]}])
        # Replace reaction for same user
        st,r=self.call("/v1/react",{"id":mid,"emoji":"😂"},tb)
        self.assertEqual(st,200)
        self.assertEqual(r["reactions"],[{"emoji":"😂","count":1,"mine":True,"names":["Bruno"]}])
        # Deterministic ordering: (-count, REACTION_ORDER)
        st,r=self.call("/v1/react",{"id":mid,"emoji":"👍"},ta)
        self.assertEqual(st,200)
        self.assertEqual([x["emoji"] for x in r["reactions"]],["👍","😂"])
        self.assertTrue(r["reactions"][0]["mine"])
        self.assertFalse(r["reactions"][1]["mine"])
        # Toggle off by sending same emoji again
        st,r=self.call("/v1/react",{"id":mid,"emoji":"👍"},ta)
        self.assertEqual(st,200)
        self.assertEqual([x["emoji"] for x in r["reactions"]],["😂"])
        # Remove via None / empty string
        st,r=self.call("/v1/react",{"id":mid,"emoji":""},tb)
        self.assertEqual(st,200)
        self.assertEqual(r["reactions"],[])
        self.call("/v1/react",{"id":mid,"emoji":"🙏"},ta)
        st,r=self.call("/v1/react",{"id":mid,"emoji":None},ta)
        self.assertEqual(st,200)
        self.assertEqual(r["reactions"],[])
        # Reacting to deleted message returns 409
        self.assertEqual(self.call("/v1/delete",{"id":mid},ta)[0],200)
        self.assertEqual(self.call("/v1/react",{"id":mid,"emoji":"👍"},tb)[0],409)

    def test_soft_delete_effects_and_idempotency(self):
        import base64
        a,ta=self.account("del-a@example.com","Ana")
        b,tb=self.account("del-b@example.com","Bruno")
        c,tc=self.account("del-c@example.com","Carla")
        jpeg=base64.b64encode(b"\xff\xd8\xffdelete-me\xff\xd9").decode()
        payload={"target":b,"body":"","caption":"Segredo foto","important":True,"client_id":"del-img-001","media_kind":"image","media":jpeg}
        mid=self.call("/v1/send",payload,ta)[1]["id"]
        self.assertEqual(self.call("/v1/react",{"id":mid,"emoji":"👍"},tb)[0],200)
        rep=self.call("/v1/send",{"target":a,"body":"Vi a foto","reply":mid,"client_id":"del-rep-001"},tb)[1]["id"]
        # Third-party 404, recipient 403
        self.assertEqual(self.call("/v1/delete",{"id":mid},tc)[0],404)
        self.assertEqual(self.call("/v1/delete",{"id":mid},tb)[0],403)
        # Send another unread important message to verify unread & pending-replies drop on delete
        mid2=self.call("/v1/send",{"target":b,"body":"Urgente","important":True,"client_id":"del-imp-002"},ta)[1]["id"]
        self.assertEqual(self.call("/v1/unread",token=tb)[1]["unread"],1)
        self.assertEqual(self.call("/v1/delete",{"id":mid},ta),(200,{"ok":True,"id":mid,"deleted":True}))
        # Idempotent delete
        self.assertEqual(self.call("/v1/delete",{"id":mid},ta),(200,{"ok":True,"id":mid,"deleted":True}))
        self.assertEqual(self.call("/v1/delete",{"id":mid2},ta)[0],200)
        # /v1/events excludes deleted messages (send a live message after mid2 so /v1/events returns immediately)
        live=self.call("/v1/send",{"target":b,"body":"Viva","client_id":"del-live-003"},ta)[1]["id"]
        ev=self.call(f"/v1/events?after={rep}",token=tb)[1]["events"]
        self.assertEqual([e["id"] for e in ev],[live])
        self.assertEqual(self.call("/v1/ack",{"ids":[live],"seen":True},tb)[0],200)
        # Unread, pending-replies, reply-requests, search, media exclude deleted
        self.assertEqual(self.call("/v1/unread",token=tb)[1]["unread"],0)
        self.assertEqual(self.call("/v1/pending-replies",token=tb)[1]["pending"],[])
        self.assertEqual(self.call("/v1/reply-requests",token=ta)[1]["sent"],[])
        self.assertEqual(self.call("/v1/media",{"id":mid},ta)[0],404)
        self.assertEqual(self.call("/v1/media",{"id":mid},tb)[0],404)
        self.assertEqual(self.call("/v1/search",{"target":a,"query":"Segredo"},tb)[1]["messages"],[])
        self.assertEqual(self.call("/v1/search",{"target":a,"query":"apagada"},tb)[1]["messages"],[])
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM attachments WHERE mid=?",(mid,)).fetchone()[0],0)
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM reactions WHERE mid=?",(mid,)).fetchone()[0],0)
        # History shows deleted flag, body, empty reactions, and updated reply_preview
        hist=self.call("/v1/history",{"target":a},tb)[1]["messages"]
        m_del=next(m for m in hist if m["id"]==mid)
        m_rep=next(m for m in hist if m["id"]==rep)
        self.assertTrue(m_del["deleted"])
        self.assertEqual(m_del["body"],"Mensagem apagada")
        self.assertEqual(m_del["reactions"],[])
        self.assertEqual(m_rep["reply_preview"],"Mensagem apagada")
        # Delete the latest message too so conversations().last reflects deleted == True
        self.assertEqual(self.call("/v1/delete",{"id":live},ta)[0],200)
        convs=self.call("/v1/conversations",token=tb)[1]["conversations"]
        direct=next(x for x in convs if x["id"]==a)
        self.assertTrue(direct["last"]["deleted"])
        self.assertEqual(direct["last"]["body"],"Mensagem apagada")
        self.assertEqual(direct["unread"],0)
        # Replying to deleted message returns 409 (normal & quick_reply)
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"Tarde","reply":mid,"client_id":"del-late-001"},tb)[0],409)
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"OK 👍","reply":mid2,"quick_reply":True,"client_id":"del-late-002"},tb)[0],409)
        # Idempotent retry of deleted client_id does not resurrect; mismatch returns 409
        self.assertEqual(self.call("/v1/send",payload,ta),(200,{"id":mid}))
        self.assertEqual(self.call("/v1/send",dict(payload,target=0),ta)[0],409)
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT body FROM messages WHERE id=?",(mid,)).fetchone()[0],"Mensagem apagada")

    def test_history_pagination_before_and_backup_with_new_tables(self):
        from backup import verified_backup
        import sqlite3
        from contextlib import closing
        a,ta=self.account("pag-a@example.com","Ana")
        b,tb=self.account("pag-b@example.com","Bruno")
        c,tc=self.account("pag-c@example.com","Carla")
        with server.db() as conn:
            ids=[]
            for i in range(130):
                mid=conn.execute("INSERT INTO messages(sender,target,body,important,created,client_id) VALUES(?,?,?,?,?,?)",
                    (a,b,f"msg-{i}",0,server.now(),f"pag-msg-{i:03d}")).lastrowid
                conn.execute("INSERT INTO receipts(mid,uid) VALUES(?,?)",(mid,b))
                ids.append(mid)
        # Recent returns 100 and has_more=True
        st,r=self.call("/v1/history",{"target":a},tb)
        self.assertEqual(st,200)
        self.assertTrue(r["has_more"])
        self.assertEqual([m["id"] for m in r["messages"]],ids[30:])
        # Before returns remaining 30 and has_more=False
        st,r2=self.call("/v1/history",{"target":a,"before":ids[30]},tb)
        self.assertEqual(st,200)
        self.assertFalse(r2["has_more"])
        self.assertEqual([m["id"] for m in r2["messages"]],ids[:30])
        # Anchor + before simultaneously -> 400
        self.assertEqual(self.call("/v1/history",{"target":a,"anchor":ids[60],"before":ids[30]},tb)[0],400)
        # Anchor has_more check
        st,r3=self.call("/v1/history",{"target":a,"anchor":ids[60]},tb)
        self.assertEqual(st,200)
        self.assertTrue(r3["has_more"])
        # Isolation: third-party sees nothing with before
        st,r4=self.call("/v1/history",{"target":a,"before":ids[30]},tc)
        self.assertEqual(st,200)
        self.assertEqual(r4["messages"],[])
        self.assertFalse(r4["has_more"])
        # Verified backup preserves reactions and deleted_messages
        self.assertEqual(self.call("/v1/react",{"id":ids[-1],"emoji":"❤️"},tb)[0],200)
        self.assertEqual(self.call("/v1/delete",{"id":ids[-2]},ta)[0],200)
        folder=Path(self.tmp.name)/"snapshots-v120"
        snap=verified_backup(server.DB,folder,retention=2)
        with closing(sqlite3.connect(snap)) as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM reactions").fetchone()[0],1)
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM deleted_messages").fetchone()[0],1)

    def test_reply_any_message_self_isolation_and_metadata(self):
        a,ta=self.account("rep-a@example.com","Ana")
        b,tb=self.account("rep-b@example.com","Bruno")
        c,tc=self.account("rep-c@example.com","Carla")
        # 1) Auto-resposta em conversa privada e no grupo Família (200) sem criar/alterar receipts do remetente
        st,priv_orig=self.call("/v1/send",{"target":b,"body":"Lembrete privado","important":True,"client_id":"rep-priv-orig-1"},ta)
        self.assertEqual(st,200)
        st,priv_self=self.call("/v1/send",{"target":b,"body":"Complemento privado","reply":priv_orig["id"],"client_id":"rep-priv-self-1"},ta)
        self.assertEqual(st,200)
        st,grp_orig=self.call("/v1/send",{"target":0,"body":"Aviso da família","important":True,"client_id":"rep-grp-orig-1"},ta)
        self.assertEqual(st,200)
        st,grp_self=self.call("/v1/send",{"target":0,"body":"Detalhe no grupo","reply":grp_orig["id"],"client_id":"rep-grp-self-1"},ta)
        self.assertEqual(st,200)
        # Resposta normal de Bruno para Ana
        st,priv_norm=self.call("/v1/send",{"target":a,"body":"Entendido!","reply":priv_orig["id"],"client_id":"rep-priv-norm-1"},tb)
        self.assertEqual(st,200)
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM receipts WHERE mid=? AND uid=?",(priv_orig["id"],a)).fetchone()[0],0)
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM receipts WHERE mid=? AND uid=?",(grp_orig["id"],a)).fetchone()[0],0)
            self.assertGreater(conn.execute("SELECT replied FROM receipts WHERE mid=? AND uid=?",(priv_orig["id"],b)).fetchone()[0],0)
        # 2) reply_sender e reply_sender_name em /v1/history e /v1/search (auto-resposta e resposta normal)
        hist_a=self.call("/v1/history",{"target":b},ta)[1]["messages"]
        m_self=next(m for m in hist_a if m["id"]==priv_self["id"])
        m_norm=next(m for m in hist_a if m["id"]==priv_norm["id"])
        self.assertEqual(m_self["reply_sender"],a)
        self.assertEqual(m_self["reply_sender_name"],"Ana")
        self.assertEqual(m_self["reply_preview"],"Lembrete privado")
        self.assertEqual(m_norm["reply_sender"],a)
        self.assertEqual(m_norm["reply_sender_name"],"Ana")
        search_a=self.call("/v1/search",{"target":b,"query":"Complemento"},ta)[1]["messages"]
        self.assertEqual(len(search_a),1)
        self.assertEqual(search_a[0]["reply_sender"],a)
        self.assertEqual(search_a[0]["reply_sender_name"],"Ana")
        hist_grp=self.call("/v1/history",{"target":0},tb)[1]["messages"]
        m_grp_self=next(m for m in hist_grp if m["id"]==grp_self["id"])
        self.assertEqual(m_grp_self["reply_sender"],a)
        self.assertEqual(m_grp_self["reply_sender_name"],"Ana")
        # 3) Isolamento histórico: membro novo no grupo não vê reply_sender/reply_sender_name/reply_preview de mensagem anterior e leva 403 ao responder
        d,td=self.account("rep-d@example.com","Daniel")
        st,grp_after=self.call("/v1/send",{"target":0,"body":"Citando antiga","reply":grp_orig["id"],"client_id":"rep-grp-after-1"},ta)
        self.assertEqual(st,200)
        hist_d=self.call("/v1/history",{"target":0},td)[1]["messages"]
        m_for_d=next(m for m in hist_d if m["id"]==grp_after["id"])
        self.assertIsNone(m_for_d["reply_sender"])
        self.assertIsNone(m_for_d["reply_sender_name"])
        self.assertIsNone(m_for_d["reply_preview"])
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"Tentando citar","reply":grp_orig["id"],"client_id":"rep-d-forbid-1"},td)[0],403)
        # 4) Rejeição 403 em cross-chat e terceiro fora da conversa
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"Cross 1","reply":priv_orig["id"],"client_id":"rep-cross-1"},ta)[0],403)
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Cross 2","reply":grp_orig["id"],"client_id":"rep-cross-2"},ta)[0],403)
        self.assertEqual(self.call("/v1/send",{"target":c,"body":"Cross 3","reply":priv_orig["id"],"client_id":"rep-cross-3"},ta)[0],403)
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"Third party","reply":priv_orig["id"],"client_id":"rep-cross-4"},tc)[0],403)
        # 5) Rejeição 409 ao responder própria mensagem apagada ou recebida apagada
        st,del_own=self.call("/v1/send",{"target":b,"body":"Vou apagar","client_id":"rep-del-own-1"},ta)
        self.assertEqual(st,200)
        self.assertEqual(self.call("/v1/delete",{"id":del_own["id"]},ta)[0],200)
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Respondendo apagada","reply":del_own["id"],"client_id":"rep-del-own-2"},ta)[0],409)
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"Respondendo apagada","reply":del_own["id"],"client_id":"rep-del-recv-1"},tb)[0],409)
        # 6) Rejeição 400 em quick_reply para própria mensagem marcada como importante
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"OK 👍","reply":priv_orig["id"],"quick_reply":True,"client_id":"rep-quick-self-1"},ta)[0],400)
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"OK 👍","reply":grp_orig["id"],"quick_reply":True,"client_id":"rep-quick-self-2"},ta)[0],400)
        # 7) Idempotência por client_id em auto-resposta (200 no retry idêntico, 409 se divergir)
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Complemento privado","reply":priv_orig["id"],"client_id":"rep-priv-self-1"},ta),(200,{"id":priv_self["id"]}))
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Outro texto","reply":priv_orig["id"],"client_id":"rep-priv-self-1"},ta)[0],409)

    def test_edit_message_window_captions_search_quotes_and_access(self):
        import base64
        a,ta=self.account("ed-a@example.com","Ana")
        b,tb=self.account("ed-b@example.com","Bruno")
        c,tc=self.account("ed-c@example.com","Carla")
        # Texto puro + no-op não marca edited_at
        st,r=self.call("/v1/send",{"target":b,"body":"Original","client_id":"ed-txt-001"},ta)
        self.assertEqual(st,200); mid=r["id"]
        st,noop=self.call("/v1/edit",{"id":mid,"body":"  Original  "},ta)
        self.assertEqual(st,200); self.assertIsNone(noop["edited_at"])
        # Edição real + reflexo em history, search, reply_preview, pinned e conversations
        self.assertEqual(self.call("/v1/pin",{"id":mid},ta)[0],200)
        st,rep=self.call("/v1/send",{"target":a,"body":"Citando","reply":mid,"client_id":"ed-rep-001"},tb)
        self.assertEqual(st,200)
        st,ed=self.call("/v1/edit",{"id":mid,"body":"Corrigida agora"},ta)
        self.assertEqual(st,200); self.assertEqual(ed["body"],"Corrigida agora"); self.assertIsNotNone(ed["edited_at"])
        hist=self.call("/v1/history",{"target":b},ta)[1]
        m0=next(x for x in hist["messages"] if x["id"]==mid)
        m1=next(x for x in hist["messages"] if x["id"]==rep["id"])
        self.assertEqual(m0["body"],"Corrigida agora"); self.assertEqual(m0["edited_at"],ed["edited_at"])
        self.assertEqual(m1["reply_preview"],"Corrigida agora")
        self.assertEqual(hist["pinned"]["body"],"Corrigida agora")
        self.assertEqual(hist["pinned"]["preview"],"Corrigida agora")
        self.assertEqual(len(self.call("/v1/search",{"target":b,"query":"Corrigida"},ta)[1]["messages"]),1)
        self.assertEqual(len(self.call("/v1/search",{"target":b,"query":"Original"},ta)[1]["messages"]),0)
        # 4000 chars UTF-8 (multibyte > 16KB no JSON) não pode retornar 413
        big="é"*4000
        st,ed_big=self.call("/v1/edit",{"id":mid,"body":big},ta)
        self.assertEqual(st,200); self.assertEqual(len(ed_big["body"]),4000)
        # Texto vazio -> 400; >4000 -> 400
        self.assertEqual(self.call("/v1/edit",{"id":mid,"body":"   "},ta)[0],400)
        self.assertEqual(self.call("/v1/edit",{"id":mid,"body":"a"*4001},ta)[0],400)
        # Acesso: destinatário 403, terceiro 404
        self.assertEqual(self.call("/v1/edit",{"id":mid,"body":"Hack"},tb)[0],403)
        self.assertEqual(self.call("/v1/edit",{"id":mid,"body":"Hack"},tc)[0],404)
        # Imagem: editar legenda e limpar para "📷 Imagem"
        jpg=base64.b64encode(b"\xff\xd8\xff\xe0test\xff\xd9").decode()
        st,img=self.call("/v1/send",{"target":b,"body":"","caption":"Legenda 1","media_kind":"image","media":jpg,"client_id":"ed-img-001"},ta)
        self.assertEqual(st,200); img_id=img["id"]
        st,ed_img=self.call("/v1/edit",{"id":img_id,"body":"Legenda nova"},ta)
        self.assertEqual(st,200); self.assertEqual(ed_img["body"],"Legenda nova")
        st,ed_clr=self.call("/v1/edit",{"id":img_id,"body":"   "},ta)
        self.assertEqual(st,200); self.assertEqual(ed_clr["body"],"📷 Imagem")
        # Conversas reflete última edição
        convs=self.call("/v1/conversations",token=tb)[1]["conversations"]
        conv_a=next(x for x in convs if x["id"]==a)
        self.assertEqual(conv_a["last"]["body"],"📷 Imagem")
        # Áudio não pode ser editado -> 400
        m4a=base64.b64encode(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00").decode()
        st,aud=self.call("/v1/send",{"target":b,"body":"🎤 Mensagem de voz","media_kind":"audio","media":m4a,"client_id":"ed-aud-001"},ta)
        self.assertEqual(st,200)
        self.assertEqual(self.call("/v1/edit",{"id":aud["id"],"body":"Tentativa"},ta)[0],400)
        # Janela expirada (>900s) -> 409
        with server.db() as conn:
            conn.execute("UPDATE messages SET created=? WHERE id=?",(server.now()-901,mid))
        self.assertEqual(self.call("/v1/edit",{"id":mid,"body":"Tarde demais"},ta)[0],409)
        # Mensagem apagada -> 409
        self.assertEqual(self.call("/v1/delete",{"id":img_id},ta)[0],200)
        self.assertEqual(self.call("/v1/edit",{"id":img_id,"body":"Depois de apagar"},ta)[0],409)

    def test_forward_text_image_audio_isolation_delete_independence_and_idempotency(self):
        import base64
        a,ta=self.account("fw-a@example.com","Ana")
        b,tb=self.account("fw-b@example.com","Bruno")
        c,tc=self.account("fw-c@example.com","Carla")
        jpg=base64.b64encode(b"\xff\xd8\xff\xe0photo\xff\xd9").decode()
        m4a=base64.b64encode(b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00").decode()
        t_id=self.call("/v1/send",{"target":b,"body":"Aviso importante","client_id":"fw-src-txt"},ta)[1]["id"]
        i_id=self.call("/v1/send",{"target":b,"body":"","caption":"Foto família","media_kind":"image","media":jpg,"client_id":"fw-src-img"},ta)[1]["id"]
        a_id=self.call("/v1/send",{"target":b,"body":"🎤 Mensagem de voz","media_kind":"audio","media":m4a,"client_id":"fw-src-aud"},ta)[1]["id"]
        # Bruno encaminha texto para grupo e imagem/áudio para Carla
        st,ft=self.call("/v1/forward",{"source_id":t_id,"target":0,"client_id":"fw-dst-txt-1"},tb)
        self.assertEqual(st,200)
        st,fi=self.call("/v1/forward",{"source_id":i_id,"target":c,"client_id":"fw-dst-img-1"},tb)
        self.assertEqual(st,200)
        st,fa=self.call("/v1/forward",{"source_id":a_id,"target":c,"client_id":"fw-dst-aud-1"},tb)
        self.assertEqual(st,200)
        # Metadados: forwarded=True e zero vazamento de source_mid
        grp_msgs=self.call("/v1/history",{"target":0},tc)[1]["messages"]
        f_msg=next(x for x in grp_msgs if x["id"]==ft["id"])
        self.assertTrue(f_msg["forwarded"])
        self.assertNotIn("source_mid",f_msg)
        self.assertEqual(f_msg["body"],"Aviso importante")
        # Apagar original mantém /v1/media da cópia encaminhada
        self.assertEqual(self.call("/v1/delete",{"id":i_id},ta)[0],200)
        self.assertEqual(self.call("/v1/media",{"id":i_id},tb)[0],404)
        st,media_copy=self.call("/v1/media",{"id":fi["id"]},tc)
        self.assertEqual(st,200); self.assertEqual(media_copy["kind"],"image"); self.assertEqual(media_copy["data"],jpg)
        st,aud_copy=self.call("/v1/media",{"id":fa["id"]},tc)
        self.assertEqual(st,200); self.assertEqual(aud_copy["kind"],"audio")
        # Encaminhar apagada -> 409; terceiro sem acesso -> 404; membro novo sem receipt -> 404
        self.assertEqual(self.call("/v1/forward",{"source_id":i_id,"target":0,"client_id":"fw-del-001"},tb)[0],409)
        self.assertEqual(self.call("/v1/forward",{"source_id":t_id,"target":0,"client_id":"fw-unauth-1"},tc)[0],404)
        d,td=self.account("fw-d@example.com","Daniel")
        self.assertEqual(self.call("/v1/forward",{"source_id":ft["id"],"target":c,"client_id":"fw-newmem-1"},td)[0],404)
        # Destinatário bloqueado -> 404
        with server.db() as conn:
            conn.execute("INSERT INTO disabled_accounts VALUES(?)",(d,))
        self.assertEqual(self.call("/v1/forward",{"source_id":t_id,"target":d,"client_id":"fw-dis-001"},tb)[0],404)
        # Idempotência client_id: retry idêntico -> 200 mesmo id; divergente -> 409; colisão /v1/send vs /v1/forward -> 409
        self.assertEqual(self.call("/v1/forward",{"source_id":t_id,"target":0,"client_id":"fw-dst-txt-1"},tb),(200,{"id":ft["id"]}))
        self.assertEqual(self.call("/v1/forward",{"source_id":t_id,"target":c,"client_id":"fw-dst-txt-1"},tb)[0],409)
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"Aviso importante","client_id":"fw-dst-txt-1"},tb)[0],409)
        self.assertEqual(self.call("/v1/forward",{"source_id":t_id,"target":c,"client_id":"fw-src-txt"},ta)[0],409)
        # Cota 128 MB -> 413
        with server.db() as conn:
            conn.execute("INSERT INTO messages(sender,target,body,important,reply,created,client_id) VALUES(?,?,?,0,NULL,?,?)",(a,b,"Big",server.now(),"fw-big-dummy"))
            dummy_id=conn.execute("SELECT last_insert_rowid()").fetchone()[0]
            conn.execute("INSERT INTO attachments VALUES(?,?,?)",(dummy_id,"image",b"\x00"*(128*1048576)))
        self.assertEqual(self.call("/v1/forward",{"source_id":fi["id"],"target":0,"client_id":"fw-quota-1"},tb)[0],413)

    def test_pin_unpin_replace_delete_edit_and_group_history_barrier(self):
        a,ta=self.account("pin-a@example.com","Ana")
        b,tb=self.account("pin-b@example.com","Bruno")
        m1=self.call("/v1/send",{"target":0,"body":"Aviso 1","client_id":"pin-g-001"},ta)[1]["id"]
        m2=self.call("/v1/send",{"target":0,"body":"Aviso 2","client_id":"pin-g-002"},tb)[1]["id"]
        # Fixar m1 no grupo e substituir por m2
        st,p1=self.call("/v1/pin",{"id":m1},ta)
        self.assertEqual(st,200); self.assertEqual(p1["pinned"]["id"],m1)
        st,p2=self.call("/v1/pin",{"id":m2},tb)
        self.assertEqual(st,200); self.assertEqual(p2["pinned"]["id"],m2)
        self.assertEqual(self.call("/v1/history",{"target":0},ta)[1]["pinned"]["id"],m2)
        # Edição refletida no banner
        self.assertEqual(self.call("/v1/edit",{"id":m2,"body":"Aviso 2 editado"},tb)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":0},ta)[1]["pinned"]["preview"],"Aviso 2 editado")
        # Barreira histórica: membro novo não vê pin anterior em history, nem pode fixar/desafixar
        c,tc=self.account("pin-c@example.com","Carla")
        self.assertIsNone(self.call("/v1/history",{"target":0},tc)[1]["pinned"])
        self.assertEqual(self.call("/v1/pin",{"id":m2},tc)[0],404)
        self.assertEqual(self.call("/v1/unpin",{"target":0},tc)[0],404)
        # Corrida: unpin com id divergente não apaga pin novo
        st,unp_race=self.call("/v1/unpin",{"target":0,"id":m1},ta)
        self.assertEqual(st,200); self.assertEqual(unp_race["pinned"]["id"],m2)
        # Deleção limpa pin automaticamente
        self.assertEqual(self.call("/v1/delete",{"id":m2},tb)[0],200)
        self.assertIsNone(self.call("/v1/history",{"target":0},ta)[1]["pinned"])
        self.assertEqual(self.call("/v1/pin",{"id":m2},ta)[0],409)
        # Privado: fixar e desafixar
        pm=self.call("/v1/send",{"target":b,"body":"Pin privado","client_id":"pin-p-001"},ta)[1]["id"]
        self.assertEqual(self.call("/v1/pin",{"id":pm},tb)[1]["pinned"]["id"],pm)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["pinned"]["id"],pm)
        self.assertIsNone(self.call("/v1/unpin",{"target":b,"id":pm},ta)[1]["pinned"])
        self.assertIsNone(self.call("/v1/history",{"target":a},tb)[1]["pinned"])

    def test_reply_group_message_in_private_security_and_metadata(self):
        a,ta=self.account("rp-a@example.com","Ana")
        b,tb=self.account("rp-b@example.com","Bruno")
        c,tc=self.account("rp-c@example.com","Carla")
        gm=self.call("/v1/send",{"target":0,"body":"Quem vem almoçar?","important":True,"client_id":"rp-grp-001"},ta)[1]["id"]
        # Bruno responde Ana no privado citando mensagem de Ana no grupo -> 200, reply_from_group=True, resolve replied
        st,dm=self.call("/v1/send",{"target":a,"body":"Eu vou sim!","reply":gm,"client_id":"rp-dm-001"},tb)
        self.assertEqual(st,200)
        hist_a=self.call("/v1/history",{"target":b},ta)[1]["messages"]
        dm_row=next(x for x in hist_a if x["id"]==dm["id"])
        self.assertTrue(dm_row["reply_from_group"])
        self.assertEqual(dm_row["reply_preview"],"Quem vem almoçar?")
        grp_a=self.call("/v1/history",{"target":0},ta)[1]["messages"]
        self.assertEqual(next(x for x in grp_a if x["id"]==gm)["replied"],1)
        # Edição e deleção da msg original no grupo refletem no reply_preview do DM
        self.assertEqual(self.call("/v1/edit",{"id":gm,"body":"Quem vem jantar?"},ta)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["reply_preview"],"Quem vem jantar?")
        # Bloqueios de segurança: DM com terceiro Carla (403), própria msg no grupo no DM (403), privado no grupo (403), quick_reply cross-chat (400)
        self.assertEqual(self.call("/v1/send",{"target":c,"body":"Fofoca","reply":gm,"client_id":"rp-bad-1"},tb)[0],403)
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Auto","reply":gm,"client_id":"rp-bad-2"},ta)[0],403)
        self.assertEqual(self.call("/v1/send",{"target":0,"body":"Priv no grupo","reply":dm["id"],"client_id":"rp-bad-3"},ta)[0],403)
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"OK 👍","reply":gm,"quick_reply":True,"client_id":"rp-bad-4"},tb)[0],400)
        # Membro novo sem receipt no grupo -> 403
        d,td=self.account("rp-d@example.com","Daniel")
        self.assertEqual(self.call("/v1/send",{"target":a,"body":"Oi","reply":gm,"client_id":"rp-bad-5"},td)[0],403)
        # Deleção da msg original no grupo reflete no reply_preview do DM
        self.assertEqual(self.call("/v1/delete",{"id":gm},ta)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["messages"][0]["reply_preview"],server.DELETED_BODY)

    def test_v140_backup_foreign_keys_and_existing_tables_unchanged(self):
        from backup import verified_backup
        a,ta=self.account("bk-a@example.com","Ana")
        b,tb=self.account("bk-b@example.com","Bruno")
        m1=self.call("/v1/send",{"target":0,"body":"Antes","client_id":"bk-v140-001"},ta)[1]["id"]
        self.assertEqual(self.call("/v1/edit",{"id":m1,"body":"Depois"},ta)[0],200)
        self.assertEqual(self.call("/v1/pin",{"id":m1},ta)[0],200)
        self.assertEqual(self.call("/v1/forward",{"source_id":m1,"target":b,"client_id":"bk-v140-002"},ta)[0],200)
        with server.db() as conn:
            msg_cols=[r["name"] for r in conn.execute("PRAGMA table_info(messages)").fetchall()]
            att_cols=[r["name"] for r in conn.execute("PRAGMA table_info(attachments)").fetchall()]
            fk_issues=conn.execute("PRAGMA foreign_key_check").fetchall()
        self.assertEqual(msg_cols,["id","sender","target","body","important","reply","created","client_id"])
        self.assertEqual(att_cols,["mid","kind","content"])
        self.assertEqual(fk_issues,[])
        bkp=verified_backup(server.DB,Path(self.tmp.name)/"backups")
        self.assertTrue(bkp.is_file())

    def test_avatar_upload_get_remove_privacy_limits_and_backup(self):
        import base64
        from backup import verified_backup
        a,ta=self.account("av-a@example.com","Ana")
        b,tb=self.account("av-b@example.com","Bruno")
        c,tc=self.account("av-c@example.com","Carla")
        with server.db() as conn:
            conn.execute("INSERT INTO administrators(uid) VALUES(?)",(a,))
        # Inicialmente sem avatar
        st,me_a=self.call("/v1/me",token=ta)
        self.assertEqual(st,200); self.assertEqual(me_a["name"],"Ana"); self.assertEqual(me_a["avatar_updated"],0)
        def get_raw(path,headers=None):
            req=Request(self.url+path,headers=headers or {})
            try:
                with urlopen(req,timeout=15) as r: return r.status,r.read(),r.headers
            except HTTPError as e: return e.code,e.read(),e.headers
        self.assertEqual(get_raw(f"/v1/avatar/{a}")[0],401)
        self.assertEqual(get_raw(f"/v1/avatar/{a}",{"Authorization":"Bearer "+tb})[0],404)
        # Rejeita base64 inválido, não-JPEG e > 192 KB
        self.assertEqual(self.call("/v1/avatar",{"data":"!!!not-base64!!!"},ta)[0],400)
        self.assertEqual(self.call("/v1/avatar",{"data":base64.b64encode(b"\x89PNG\r\n\x1a\n1234").decode()},ta)[0],400)
        big_jpg=b"\xff\xd8\xff"+b"\x00"*(server.AVATAR_MAX_BYTES)+b"\xff\xd9"
        self.assertEqual(self.call("/v1/avatar",{"data":base64.b64encode(big_jpg).decode()},ta)[0],413)
        # Upload JPEG válido e atualização monotônica
        jpg1=b"\xff\xd8\xff\xe0"+b"\x11"*64+b"\xff\xd9"
        jpg2=b"\xff\xd8\xff\xe0"+b"\x22"*64+b"\xff\xd9"
        st,up1=self.call("/v1/avatar",{"data":base64.b64encode(jpg1).decode()},ta)
        self.assertEqual(st,200); self.assertTrue(up1["ok"]); self.assertGreater(up1["avatar_updated"],0)
        st,up2=self.call("/v1/avatar",{"data":base64.b64encode(jpg2).decode()},ta)
        self.assertEqual(st,200); self.assertGreater(up2["avatar_updated"],up1["avatar_updated"])
        ts=up2["avatar_updated"]
        # GET autenticado (Android Bearer e Web Cookie + headers)
        st,body,hdrs=get_raw(f"/v1/avatar/{a}?v={ts}",{"Authorization":"Bearer "+tb})
        self.assertEqual(st,200); self.assertEqual(body,jpg2)
        self.assertEqual(hdrs["Content-Type"],"image/jpeg")
        self.assertEqual(hdrs["Cache-Control"],"private, no-store")
        self.assertEqual(hdrs["X-Content-Type-Options"],"nosniff")
        # X-FamilyChat-Uid divergente -> 401; Sec-Fetch-Site cross-site -> 403
        self.assertEqual(get_raw(f"/v1/avatar/{a}",{"Authorization":"Bearer "+tb,"X-FamilyChat-Uid":str(a)})[0],401)
        self.assertEqual(get_raw(f"/v1/avatar/{a}",{"X-FamilyChat-Web":"1","Sec-Fetch-Site":"cross-site"})[0],403)
        # Campos aditivos em /v1/me, /v1/people, /v1/conversations e /v1/history
        self.assertEqual(self.call("/v1/me",token=ta)[1]["avatar_updated"],ts)
        people_b=self.call("/v1/people",token=tb)[1]["people"]
        self.assertEqual(next(p for p in people_b if p["id"]==a)["avatar_updated"],ts)
        convs_b=self.call("/v1/conversations",token=tb)[1]["conversations"]
        grp=next(x for x in convs_b if x["id"]==0)
        self.assertEqual(grp["avatar_updated"],0); self.assertNotIn("typing",grp)
        dm_a=next(x for x in convs_b if x["id"]==a)
        self.assertEqual(dm_a["avatar_updated"],ts); self.assertNotIn("typing",dm_a)
        self.assertEqual(self.call("/v1/history",{"target":a},tb)[1]["avatar_updated"],ts)
        self.assertEqual(self.call("/v1/history",{"target":0},tb)[1]["avatar_updated"],0)
        # Membro bloqueado -> 404 no GET /v1/avatar
        self.assertEqual(self.call("/v1/avatar",{"data":base64.b64encode(jpg1).decode()},tc)[0],200)
        self.assertEqual(self.call("/v1/admin/member",{"id":c,"disabled":True},ta)[0],200)
        self.assertEqual(get_raw(f"/v1/avatar/{c}",{"Authorization":"Bearer "+tb})[0],404)
        # Backup e integridade de tabelas
        bkp=verified_backup(server.DB,Path(self.tmp.name)/"backups-av")
        self.assertTrue(bkp.is_file())
        with server.db() as conn:
            self.assertEqual([r["name"] for r in conn.execute("PRAGMA table_info(messages)").fetchall()],["id","sender","target","body","important","reply","created","client_id"])
            self.assertEqual([r["name"] for r in conn.execute("PRAGMA table_info(attachments)").fetchall()],["mid","kind","content"])
            self.assertEqual(conn.execute("PRAGMA foreign_key_check").fetchall(),[])
        # Remover avatar
        st,rm=self.call("/v1/avatar",{"data":""},ta)
        self.assertEqual(st,200); self.assertEqual(rm["avatar_updated"],0)
        self.assertEqual(get_raw(f"/v1/avatar/{a}",{"Authorization":"Bearer "+tb})[0],404)

    def test_typing_ephemeral_isolation_ttl_cleanup_and_no_push(self):
        from unittest.mock import patch
        a,ta=self.account("tp-a@example.com","Ana")
        b,tb=self.account("tp-b@example.com","Bruno")
        c,tc=self.account("tp-c@example.com","Carla")
        with server.db() as conn:
            conn.execute("INSERT INTO administrators(uid) VALUES(?)",(a,))
        # Validações básicas
        self.assertEqual(self.call("/v1/typing",{"target":a,"state":"typing"},ta)[0],400)
        self.assertEqual(self.call("/v1/typing",{"target":0,"state":"invalid"},ta)[0],400)
        self.assertEqual(self.call("/v1/typing",{"target":99999,"state":"typing"},ta)[0],404)
        # Não enfileira push
        while not server.PUSH_QUEUE.empty():
            server.PUSH_QUEUE.get_nowait(); server.PUSH_QUEUE.task_done()
        self.assertEqual(self.call("/v1/typing",{"target":b,"state":"typing"},ta)[0],200)
        self.assertTrue(server.PUSH_QUEUE.empty())
        # Isolamento DM: Bruno vê Ana, Ana não se vê, Carla não vê e grupo não vê
        self.assertEqual(self.call("/v1/history",{"target":a},tb)[1]["typing"],[{"uid":a,"name":"Ana","state":"typing"}])
        self.assertEqual(self.call("/v1/history",{"target":b},ta)[1]["typing"],[])
        self.assertEqual(self.call("/v1/history",{"target":a},tc)[1]["typing"],[])
        self.assertEqual(self.call("/v1/history",{"target":0},tb)[1]["typing"],[])
        # /v1/conversations nunca inclui typing
        for conv in self.call("/v1/conversations",token=tb)[1]["conversations"]:
            self.assertNotIn("typing",conv)
        # /v1/send limpa typing do chat atual imediatamente
        self.assertEqual(self.call("/v1/send",{"target":b,"body":"Oi","client_id":"tp-send-001"},ta)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":a},tb)[1]["typing"],[])
        # Grupo: ordenação alfabética e múltiplos estados (recording + typing)
        self.assertEqual(self.call("/v1/typing",{"target":0,"state":"recording"},tc)[0],200)
        self.assertEqual(self.call("/v1/typing",{"target":0,"state":"typing"},tb)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":0},ta)[1]["typing"],[
            {"uid":b,"name":"Bruno","state":"typing"},
            {"uid":c,"name":"Carla","state":"recording"},
        ])
        # Logout limpa todas as entradas de typing do usuário
        self.assertEqual(self.call("/v1/logout",{},tb)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":0},ta)[1]["typing"],[{"uid":c,"name":"Carla","state":"recording"}])
        # Bloquear membro limpa typing imediatamente
        self.assertEqual(self.call("/v1/admin/member",{"id":c,"disabled":True},ta)[0],200)
        self.assertEqual(self.call("/v1/history",{"target":0},ta)[1]["typing"],[])
        # Expiração por TTL (6.0s)
        d,td=self.account("tp-d@example.com","Daniel")
        base_t=1000.0
        with patch("server.time.monotonic",return_value=base_t):
            self.assertEqual(self.call("/v1/typing",{"target":0,"state":"typing"},td)[0],200)
        with patch("server.time.monotonic",return_value=base_t+server.TYPING_TTL_SECONDS+0.1):
            self.assertEqual(self.call("/v1/history",{"target":0},ta)[1]["typing"],[])

    def test_v160_age_encrypted_backup_rotation_and_offsite_compat(self):
        import shutil, subprocess
        from unittest.mock import patch
        from backup import verified_backup, load_backup_recipient
        age_bin = shutil.which("age") or str(Path.home() / ".local" / "bin" / "age")
        keygen_bin = shutil.which("age-keygen") or str(Path.home() / ".local" / "bin" / "age-keygen")
        if not (Path(age_bin).is_file() and Path(keygen_bin).is_file()):
            self.skipTest("age não instalado neste host")
        orig_path = os.environ.get("PATH", "")
        bin_dir = str(Path(age_bin).parent)
        if bin_dir not in orig_path.split(":"):
            os.environ["PATH"] = bin_dir + ":" + orig_path
        try:
            self.account("age-a@example.com", "Ana")
            key_file = Path(self.tmp.name) / "age.key"
            pub_file = Path(self.tmp.name) / "backup-recipient.pub"
            subprocess.check_output([keygen_bin, "-o", str(key_file)], stderr=subprocess.STDOUT, text=True)
            pub = subprocess.check_output([keygen_bin, "-y", str(key_file)], text=True).strip()
            pub_file.write_text(pub + "\n", encoding="utf-8")
            self.assertEqual(load_backup_recipient(pub_file), pub)
            # Recusa chave privada no arquivo de destinatário
            bad_file = Path(self.tmp.name) / "bad.pub"
            bad_file.write_text(key_file.read_text(encoding="utf-8"), encoding="utf-8")
            with self.assertRaises(RuntimeError):
                load_backup_recipient(bad_file)
            # Backup cifrado via env var: .sqlite3.age com 0600, sem .sqlite3 residual
            bdir = Path(self.tmp.name) / "enc-backups"
            with patch.dict(os.environ, {"FAMILYCHAT_BACKUP_AGE_RECIPIENT_FILE": str(pub_file)}):
                verified_backup(server.DB, bdir, retention=2)
                verified_backup(server.DB, bdir, retention=2)
                b3 = verified_backup(server.DB, bdir, retention=2)
            self.assertTrue(b3.name.endswith(".sqlite3.age"))
            self.assertEqual(b3.stat().st_mode & 0o777, 0o600)
            self.assertEqual(list(bdir.glob("*.sqlite3")), [])
            self.assertEqual(len(list(bdir.glob("familychat-*.sqlite3.age"))), 2)
            # Decifragem e integridade SQLite
            raw = subprocess.check_output([age_bin, "-d", "-i", str(key_file), str(b3)])
            self.assertTrue(raw.startswith(b"SQLite format 3\x00"))
            # encrypt=False e offsite-staging não cifram
            offsite = Path(self.tmp.name) / "offsite-staging"
            with patch.dict(os.environ, {"FAMILYCHAT_BACKUP_AGE_RECIPIENT_FILE": str(pub_file)}):
                plain_off = verified_backup(server.DB, offsite, retention=2)
                plain_exp = verified_backup(server.DB, bdir, retention=2, encrypt=False)
            self.assertTrue(plain_off.name.endswith(".sqlite3"))
            self.assertTrue(plain_exp.name.endswith(".sqlite3"))
        finally:
            os.environ["PATH"] = orig_path

    def test_v160_persistent_rate_limits_and_xff_anti_spoofing(self):
        def post_xff(payload, xff):
            req = Request(
                self.url + "/v1/login",
                data=json.dumps(payload).encode(),
                headers={"Content-Type": "application/json", "X-Forwarded-For": xff},
            )
            try:
                with urlopen(req, timeout=15) as r:
                    return r.status
            except HTTPError as e:
                return e.code

        # 1) Persistente sobrevive a LIMITS.clear() e nunca grava e-mail ou IP em claro
        mail = "rl-persist@example.com"
        for _ in range(8):
            st, _ = self.call("/v1/login", {"email": mail, "password": "wrong-password-1"})
            self.assertEqual(st, 401)
        server.LIMITS.clear()
        st, _ = self.call("/v1/login", {"email": mail, "password": "wrong-password-1"})
        self.assertEqual(st, 429)
        with server.db() as conn:
            buckets = [r["bucket"] for r in conn.execute("SELECT bucket FROM rate_limits").fetchall()]
        self.assertTrue(buckets)
        for b in buckets:
            self.assertNotIn(mail, b)
            self.assertNotIn("127.0.0.1", b)
        # 2) Anti-spoofing de X-Forwarded-For: usa o ÚLTIMO IP válido quando peer é privado/loopback
        for i in range(25):
            st = post_xff(
                {"email": f"spray{i}@example.com", "password": "wrong-password-1"},
                f"198.51.100.{i + 1}, 203.0.113.99",
            )
            self.assertEqual(st, 401)
        st_blk = post_xff(
            {"email": "spray-over@example.com", "password": "wrong-password-1"},
            "198.51.100.250, 203.0.113.99",
        )
        self.assertEqual(st_blk, 429)

    def test_v160_sessions_list_revoke_backfill_throttle_and_security_headers(self):
        import base64
        from unittest.mock import patch
        a, ta = self.account("ses-a@example.com", "Ana")
        b, tb = self.account("ses-b@example.com", "Bruno")
        # Cria segunda sessão com rótulo de dispositivo
        st, login2 = self.call("/v1/login", {"email": "ses-a@example.com", "password": "test-password-123", "device": "Samsung Galaxy S24"})
        self.assertEqual(st, 200)
        ta2 = login2["token"]
        # Cria sessão legada (sem linha em session_meta) para testar backfill
        legacy_tok = "legacy-token-pre-160-0001"
        legacy_dig = server.digest(legacy_tok)
        with server.db() as conn:
            conn.execute("INSERT INTO sessions VALUES(?,?,?)", (legacy_dig, a, server.now() + 86400))
            conn.execute("INSERT INTO push_subscriptions VALUES(?,?,?,?)", ("https://fcm.googleapis.com/fcm/send/leg1", legacy_dig, "k", "a"))
        # GET /v1/sessions lista as 3 sessões, atual primeiro, com backfill da legada e sem digest/token
        st, res = self.call("/v1/sessions", token=ta2)
        self.assertEqual(st, 200)
        sessions = res["sessions"]
        self.assertEqual(len(sessions), 3)
        self.assertTrue(sessions[0]["current"])
        self.assertEqual(sessions[0]["label"], "Samsung Galaxy S24")
        for s in sessions:
            self.assertNotIn("digest", s)
            self.assertNotIn("token", s)
        # Não pode revogar a sessão atual -> 400
        self.assertEqual(self.call("/v1/sessions/revoke", {"id": sessions[0]["id"]}, ta2)[0], 400)
        # Outro usuário não pode revogar sessão de Ana -> 404
        self.assertEqual(self.call("/v1/sessions/revoke", {"id": sessions[1]["id"]}, tb)[0], 404)
        # Revoga sessão legada -> 200, derruba sessão e push_subscriptions por cascade
        leg_item = next(s for s in sessions if s["label"] == "Sessão anterior")
        self.assertEqual(self.call("/v1/sessions/revoke", {"id": leg_item["id"]}, ta2)[0], 200)
        self.assertEqual(self.call("/v1/me", token=legacy_tok)[0], 401)
        with server.db() as conn:
            self.assertIsNone(conn.execute("SELECT 1 FROM push_subscriptions WHERE session=?", (legacy_dig,)).fetchone())
        # Throttle de last_seen (>= 300s)
        with server.db() as conn:
            before_ls = conn.execute("SELECT last_seen FROM session_meta WHERE digest=?", (server.digest(ta2),)).fetchone()["last_seen"]
        with patch("server.now", return_value=before_ls + 120):
            self.assertEqual(self.call("/v1/me", token=ta2)[0], 200)
        with server.db() as conn:
            mid_ls = conn.execute("SELECT last_seen FROM session_meta WHERE digest=?", (server.digest(ta2),)).fetchone()["last_seen"]
        self.assertEqual(mid_ls, before_ls)
        with patch("server.now", return_value=before_ls + 360):
            self.assertEqual(self.call("/v1/me", token=ta2)[0], 200)
        with server.db() as conn:
            after_ls = conn.execute("SELECT last_seen FROM session_meta WHERE digest=?", (server.digest(ta2),)).fetchone()["last_seen"]
        self.assertEqual(after_ls, before_ls + 360)
        # Cabeçalhos de segurança em /app/, /v1/me, /v1/avatar/<uid> e /download/familychat.apk
        jpg = base64.b64encode(b"\xff\xd8\xff\xe0av\xff\xd9").decode()
        self.assertEqual(self.call("/v1/avatar", {"data": jpg}, ta2)[0], 200)
        apk_path = Path(self.tmp.name) / "dummy.apk"
        apk_path.write_bytes(b"PK\x03\x04dummyapk")
        with patch.object(server, "APK", apk_path):
            for path, hdrs in (
                ("/app/", {}),
                ("/v1/me", {"Authorization": "Bearer " + ta2}),
                (f"/v1/avatar/{a}", {"Authorization": "Bearer " + ta2}),
                ("/download/familychat.apk", {}),
            ):
                with urlopen(Request(self.url + path, headers=hdrs), timeout=15) as r:
                    self.assertEqual(r.status, 200, path)
                    self.assertEqual(r.headers.get("X-Content-Type-Options"), "nosniff")
                    self.assertEqual(r.headers.get("Referrer-Policy"), "no-referrer")
                    self.assertEqual(r.headers.get("Cross-Origin-Opener-Policy"), "same-origin")
                    self.assertEqual(r.headers.get("Cross-Origin-Resource-Policy"), "same-origin")
                    self.assertIn("geolocation=()", r.headers.get("Permissions-Policy") or "")
        # Zero ALTER TABLE nas tabelas pré-existentes
        with server.db() as conn:
            sess_cols = [r[1] for r in conn.execute("PRAGMA table_info(sessions)").fetchall()]
            self.assertEqual(sess_cols, ["digest", "uid", "expires"])

    def test_password_min_length_six(self):
        admin_uid, admin_tok = self.account("adm-pw6@example.com", "Admin")
        with server.db() as conn:
            conn.execute("INSERT INTO administrators VALUES(?)", (admin_uid,))
            conn.execute("INSERT INTO invites VALUES(?,?,?)", ("pw6@example.com", server.digest("inv-pw6"), server.now() + 3600))
        st_short, body_short = self.call("/v1/register", {"email": "pw6@example.com", "name": "Maria", "password": "12345", "invite": "inv-pw6"})
        self.assertEqual(st_short, 400)
        self.assertIn("6 caracteres", body_short.get("error", ""))
        st_ok, reg = self.call("/v1/register", {"email": "pw6@example.com", "name": "Maria", "password": "123456", "invite": "inv-pw6"})
        self.assertEqual(st_ok, 200)
        tok = reg["token"]
        uid = reg["uid"]
        self.assertEqual(self.call("/v1/password", {"current": "123456", "password": "abcde"}, tok)[0], 400)
        self.assertEqual(self.call("/v1/password", {"current": "123456", "password": "abcdef"}, tok)[0], 200)
        code = self.call("/v1/admin/recovery", {"id": uid}, admin_tok)[1]["code"]
        self.assertEqual(self.call("/v1/recover", {"email": "pw6@example.com", "code": code, "password": "65432"})[0], 400)
        self.assertEqual(self.call("/v1/recover", {"email": "pw6@example.com", "code": code, "password": "654321"})[0], 200)
        self.assertEqual(self.call("/v1/login", {"email": "pw6@example.com", "password": "654321"})[0], 200)

    def _write_key_file(self, name="master.key", hex_key=None, mode=0o600):
        import secrets
        key_hex = hex_key if hex_key is not None else secrets.token_hex(32)
        p = Path(self.tmp.name) / name
        p.write_text(key_hex + "\n", encoding="ascii")
        os.chmod(p, mode)
        return p, key_hex

    def test_v170_vault_loading_permissions_and_no_env_secret(self):
        import secrets
        good_hex = secrets.token_hex(32)
        good_path, _ = self._write_key_file("good.key", good_hex, mode=0o600)

        # 1. Segredo em variável de ambiente é bloqueado
        os.environ["FAMILYCHAT_MASTER_KEY"] = good_hex
        try:
            with self.assertRaises(vault_mod.VaultConfigError):
                vault_mod.Vault.from_file(good_path)
            with self.assertRaises(vault_mod.VaultConfigError):
                server.init()
        finally:
            os.environ.pop("FAMILYCHAT_MASTER_KEY", None)

        # 2. Arquivo inexistente -> VaultKeyMissingError
        with self.assertRaises(vault_mod.VaultKeyMissingError):
            vault_mod.Vault.from_file(Path(self.tmp.name) / "missing.key")

        # 3. Diretório em vez de arquivo regular -> VaultConfigError
        dir_path = Path(self.tmp.name) / "keydir"
        dir_path.mkdir(mode=0o700)
        with self.assertRaises(vault_mod.VaultConfigError):
            vault_mod.Vault.from_file(dir_path)

        # 4. Arquivo grande (> 256 bytes) -> VaultConfigError
        big_path = Path(self.tmp.name) / "big.key"
        big_path.write_text(good_hex + (" " * 250), encoding="ascii")
        os.chmod(big_path, 0o600)
        with self.assertRaises(vault_mod.VaultConfigError):
            vault_mod.Vault.from_file(big_path)

        # 5. Permissões inseguras (0644) recusadas com strict_perms=True; 0400 e 0600 aceitas
        open_path, _ = self._write_key_file("open.key", good_hex, mode=0o644)
        with self.assertRaises(vault_mod.VaultConfigError):
            vault_mod.Vault.from_file(open_path, strict_perms=True)
        ro_path, _ = self._write_key_file("ro.key", good_hex, mode=0o400)
        v_ro = vault_mod.Vault.from_file(ro_path)
        self.assertEqual(repr(v_ro), f"<Vault active key_id={v_ro.key_id_prefix}...>")
        self.assertNotIn(good_hex, repr(v_ro))
        v_ro.close()

        # 6. Hex inválido / tamanho errado / chave degenerada -> VaultConfigError
        for bad_name, bad_val in (
            ("short.key", "abcd1234"),
            ("nonhex.key", "z" * 64),
            ("zeros.key", "00" * 32),
            ("lowent.key", "ab" * 32),
        ):
            bp, _ = self._write_key_file(bad_name, bad_val, mode=0o600)
            with self.assertRaises(vault_mod.VaultConfigError, msg=bad_name):
                vault_mod.Vault.from_file(bp)

        # 7. Memória zerada no close() e recusa após fechado
        v = vault_mod.Vault.from_file(good_path)
        kek_ref = v._kek
        sub_refs = list(v._subkeys.values())
        self.assertEqual(len(sub_refs), 7)
        v.close()
        self.assertTrue(all(b == 0 for b in kek_ref))
        for sb in sub_refs:
            self.assertTrue(all(b == 0 for b in sb))
        with self.assertRaises(vault_mod.VaultUnavailableError):
            v.encrypt_text("oi", "messages", "body", "1")

    def test_v170_encryption_at_rest_roundtrip_and_aad_binding(self):
        import base64
        key_path, _ = self._write_key_file("enc.key", mode=0o600)
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"] = str(key_path)
        server.init()
        self.assertIsNotNone(server.VAULT)

        a, ta = self.account("enc-a@example.com", "Ana")
        b, tb = self.account("enc-b@example.com", "Bruno")

        # /v1/me expõe encryption_at_rest=True; /v1/version não expõe
        st, me = self.call("/v1/me", token=ta)
        self.assertEqual(st, 200)
        self.assertTrue(me.get("encryption_at_rest"))
        st, ver = self.call("/v1/version")
        self.assertEqual(st, 200)
        self.assertEqual(ver["version"], "1.9.0")
        self.assertEqual(ver["version_code"], 190)
        self.assertNotIn("encryption_at_rest", ver)
        self.assertNotIn("key_id", ver)

        # Mensagem normal, literal "fc1:texto", reply, edit, forward, delete
        secret_msg = "Segredo familiar super confidencial 123"
        st, r1 = self.call("/v1/send", {"target": b, "body": secret_msg, "important": True, "client_id": "enc-msg-0001"}, ta)
        self.assertEqual(st, 200)
        mid1 = r1["id"]
        # Idempotência com mensagem cifrada
        st, r1_dup = self.call("/v1/send", {"target": b, "body": secret_msg, "important": True, "client_id": "enc-msg-0001"}, ta)
        self.assertEqual(st, 200)
        self.assertEqual(r1_dup["id"], mid1)

        st, r_lit = self.call("/v1/send", {"target": b, "body": "fc1:texto", "client_id": "enc-msg-0002"}, ta)
        self.assertEqual(st, 200)
        mid_lit = r_lit["id"]

        st, r_rep = self.call("/v1/send", {"target": a, "body": "Respondendo!", "reply": mid1, "client_id": "enc-msg-0003"}, tb)
        self.assertEqual(st, 200)
        mid_rep = r_rep["id"]

        self.assertEqual(self.call("/v1/edit", {"id": mid_rep, "body": "Respondendo editado!"}, tb)[0], 200)
        st, r_fwd = self.call("/v1/forward", {"source_id": mid1, "target": 0, "client_id": "enc-fwd-0001"}, ta)
        self.assertEqual(st, 200)
        mid_fwd = r_fwd["id"]
        self.assertEqual(self.call("/v1/pin", {"id": mid1}, ta)[0], 200)

        # Imagem, áudio, avatar, push_key e push_subscription
        jpg_bytes = b"\xff\xd8\xff\xe0" + b"JPEGDATA12345678" + b"\xff\xd9"
        m4a_bytes = b"\x00\x00\x00\x18ftypM4A " + b"AUDIODATA12345678"
        st, r_img = self.call("/v1/send", {"target": b, "body": "Foto secreta", "media_kind": "image", "media": base64.b64encode(jpg_bytes).decode(), "client_id": "enc-img-0001"}, ta)
        self.assertEqual(st, 200)
        mid_img = r_img["id"]
        st, r_aud = self.call("/v1/send", {"target": b, "body": "", "media_kind": "audio", "media": base64.b64encode(m4a_bytes).decode(), "client_id": "enc-aud-0001"}, ta)
        self.assertEqual(st, 200)
        mid_aud = r_aud["id"]
        self.assertEqual(self.call("/v1/avatar", {"data": base64.b64encode(jpg_bytes).decode()}, ta)[0], 200)

        st, pk = self.call("/v1/push/key", token=ta)
        self.assertEqual(st, 200)
        self.assertTrue(pk["key"])

        p256dh_plain = base64.urlsafe_b64encode(b"\x04" + bytes(range(64))).decode().rstrip("=")
        auth_plain = base64.urlsafe_b64encode(bytes(range(16))).decode().rstrip("=")
        ep = "https://fcm.googleapis.com/fcm/send/enc-sub-001"
        req = Request(
            self.url + "/v1/push/subscribe",
            data=json.dumps({"endpoint": ep, "keys": {"p256dh": p256dh_plain, "auth": auth_plain}}).encode(),
            headers={"Authorization": "Bearer " + ta, "Content-Type": "application/json", "X-FamilyChat-Web": "1", "Sec-Fetch-Site": "same-origin"},
        )
        with urlopen(req, timeout=15) as resp:
            self.assertEqual(resp.status, 200)

        # Inspeção do SQLite cru: tudo cifrado, zero plaintext em disco
        with server.db() as conn:
            raw_msgs = conn.execute("SELECT id, body FROM messages").fetchall()
            self.assertGreaterEqual(len(raw_msgs), 6)
            for row in raw_msgs:
                self.assertTrue(vault_mod.is_encrypted_text(row["body"]), f"msg {row['id']} não cifrada")
                self.assertNotIn("Segredo familiar", row["body"])
                self.assertNotEqual(row["body"], "fc1:texto")
            raw_atts = conn.execute("SELECT mid, content FROM attachments").fetchall()
            self.assertEqual(len(raw_atts), 2)
            for row in raw_atts:
                self.assertTrue(vault_mod.is_encrypted_blob(row["content"]))
                self.assertNotIn(b"JPEGDATA", row["content"])
                self.assertNotIn(b"AUDIODATA", row["content"])
            raw_av = conn.execute("SELECT content FROM avatars WHERE uid=?", (a,)).fetchone()
            self.assertTrue(vault_mod.is_encrypted_blob(raw_av["content"]))
            raw_pk = conn.execute("SELECT pem FROM push_keys WHERE id=1").fetchone()
            self.assertTrue(vault_mod.is_encrypted_text(raw_pk["pem"]))
            self.assertNotIn("BEGIN PRIVATE KEY", raw_pk["pem"])
            raw_sub = conn.execute("SELECT p256dh, auth FROM push_subscriptions WHERE endpoint=?", (ep,)).fetchone()
            self.assertTrue(vault_mod.is_encrypted_text(raw_sub["p256dh"]))
            self.assertTrue(vault_mod.is_encrypted_text(raw_sub["auth"]))
            self.assertNotEqual(raw_sub["p256dh"], p256dh_plain)
            self.assertNotEqual(raw_sub["auth"], auth_plain)

        # Roundtrip de leitura via API
        st, hist = self.call("/v1/history", {"target": b}, ta)
        self.assertEqual(st, 200)
        by_id = {m["id"]: m for m in hist["messages"]}
        self.assertEqual(by_id[mid1]["body"], secret_msg)
        self.assertEqual(by_id[mid_lit]["body"], "fc1:texto")
        self.assertEqual(by_id[mid_rep]["body"], "Respondendo editado!")
        self.assertEqual(by_id[mid_rep]["reply_preview"], secret_msg)
        self.assertEqual(hist["pinned"]["body"], secret_msg)
        self.assertEqual(self.call("/v1/media", {"id": mid_img}, tb)[1]["data"], base64.b64encode(jpg_bytes).decode())
        self.assertEqual(self.call("/v1/media", {"id": mid_aud}, tb)[1]["data"], base64.b64encode(m4a_bytes).decode())
        with urlopen(Request(self.url + f"/v1/avatar/{a}", headers={"Authorization": "Bearer " + tb}), timeout=15) as r:
            self.assertEqual(r.read(), jpg_bytes)
        self.assertEqual(self.call("/v1/events?after=0", token=tb)[1]["events"][0]["body"], secret_msg)
        self.assertEqual(self.call("/v1/reply-requests", token=ta)[1]["sent"][0]["body"], secret_msg)
        self.assertEqual(self.call("/v1/delete", {"id": mid_fwd}, ta)[0], 200)
        with server.db() as conn:
            del_body = conn.execute("SELECT body FROM messages WHERE id=?", (mid_fwd,)).fetchone()["body"]
            self.assertTrue(vault_mod.is_encrypted_text(del_body))
            self.assertNotIn("Mensagem apagada", del_body)

        # Anti-transplante AAD: copiar ciphertext de mid1 para mid_lit falha na autenticação
        with server.db() as conn:
            ct1 = conn.execute("SELECT body FROM messages WHERE id=?", (mid1,)).fetchone()["body"]
            conn.execute("UPDATE messages SET body=? WHERE id=?", (ct1, mid_lit))
        with self.assertRaises(vault_mod.VaultDecryptError) as ctx:
            server.dec_text(ct1, "messages", "body", mid_lit)
        self.assertNotIn(secret_msg, str(ctx.exception))
        self.assertNotIn(ct1, str(ctx.exception))
        st_err, err_body = self.call("/v1/history", {"target": b}, ta)
        self.assertEqual(st_err, 500)
        self.assertNotIn(secret_msg, json.dumps(err_body))

    def test_v170_search_encrypted_membership_unicode_deleted_and_limits(self):
        key_path, _ = self._write_key_file("search.key", mode=0o600)
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"] = str(key_path)
        server.init()

        a, ta = self.account("srch-a@example.com", "Ana")
        b, tb = self.account("srch-b@example.com", "Bruno")

        # Mensagem antiga no grupo antes de Carla entrar (barreira histórica)
        st, r_early = self.call("/v1/send", {"target": 0, "body": "Segredo antigo de família: café especial", "client_id": "srch-early-0001"}, ta)
        self.assertEqual(st, 200)
        early_mid = r_early["id"]

        # Carla entra depois
        c, tc = self.account("srch-c@example.com", "Carla")

        # Mensagem com acento e reply + mensagem apagada
        st, r_accent = self.call("/v1/send", {"target": 0, "body": "Café da manhã no sábado", "client_id": "srch-acc-0001"}, ta)
        self.assertEqual(st, 200)
        acc_mid = r_accent["id"]
        st, r_rep = self.call("/v1/send", {"target": 0, "body": "Adorei o café também!", "reply": acc_mid, "client_id": "srch-rep-0001"}, tb)
        self.assertEqual(st, 200)
        rep_mid = r_rep["id"]
        st, r_del = self.call("/v1/send", {"target": 0, "body": "Café que será apagado", "client_id": "srch-del-0001"}, ta)
        self.assertEqual(st, 200)
        self.assertEqual(self.call("/v1/delete", {"id": r_del["id"]}, ta)[0], 200)

        # Inserir > 550 mensagens cifradas diretamente para cruzar SEARCH_BATCH_SIZE=500
        ts = server.now()
        with server.db() as conn:
            conn.execute("BEGIN IMMEDIATE")
            for i in range(560):
                body_plain = f"Conversa cotidiana número {i}"
                mid = conn.execute(
                    "INSERT INTO messages(sender,target,body,important,reply,created,client_id) VALUES(?,0,'',0,NULL,?,?)",
                    (a, ts, f"bulk-srch-{i:04d}"),
                ).lastrowid
                conn.execute("UPDATE messages SET body=? WHERE id=?", (server.enc_text(body_plain, "messages", "body", mid), mid))
                conn.executemany("INSERT INTO receipts(mid,uid) VALUES(?,?)", [(mid, b), (mid, c)])

        # Ana busca "CAFÉ" (case-insensitive + acento, atravessando >550 msgs)
        st, res_a = self.call("/v1/search", {"target": 0, "query": "CAFÉ"}, ta)
        self.assertEqual(st, 200)
        ids_a = [m["id"] for m in res_a["messages"]]
        self.assertEqual(ids_a, [early_mid, acc_mid, rep_mid])
        self.assertNotIn(r_del["id"], ids_a)
        rep_item = next(m for m in res_a["messages"] if m["id"] == rep_mid)
        self.assertEqual(rep_item["reply_preview"], "Café da manhã no sábado")
        for internal_key in ("_reply_id", "_reply_body", "_reply_deleted", "_reply_media_kind"):
            self.assertNotIn(internal_key, rep_item)

        # Carla NÃO vê a mensagem anterior à sua entrada
        st, res_c = self.call("/v1/search", {"target": 0, "query": "café"}, tc)
        self.assertEqual(st, 200)
        ids_c = [m["id"] for m in res_c["messages"]]
        self.assertEqual(ids_c, [acc_mid, rep_mid])
        self.assertNotIn(early_mid, ids_c)

        # Rate limit dedicado de busca (30/min -> 31ª retorna 429)
        server.LIMITS.clear()
        for _ in range(30):
            st_ok, _ = self.call("/v1/search", {"target": 0, "query": "café"}, tb)
            self.assertEqual(st_ok, 200)
        st_429, _ = self.call("/v1/search", {"target": 0, "query": "café"}, tb)
        self.assertEqual(st_429, 429)

    def test_v170_migrate_encryption_idempotent_and_fail_closed_startup(self):
        import base64
        from backup import verified_backup

        # 1. Fase legada (sem cofre)
        self.assertIsNone(server.VAULT)
        a, ta = self.account("mig-a@example.com", "Ana")
        b, tb = self.account("mig-b@example.com", "Bruno")
        self.assertFalse(self.call("/v1/me", token=ta)[1]["encryption_at_rest"])
        st, r_leg = self.call("/v1/send", {"target": b, "body": "Mensagem legada em claro", "client_id": "mig-leg-0001"}, ta)
        self.assertEqual(st, 200)
        leg_mid = r_leg["id"]
        jpg = b"\xff\xd8\xff\xe0" + b"LEGACYJPG" + b"\xff\xd9"
        st, r_img = self.call("/v1/send", {"target": b, "body": "Foto legada", "media_kind": "image", "media": base64.b64encode(jpg).decode(), "client_id": "mig-img-0001"}, ta)
        self.assertEqual(st, 200)
        img_mid = r_img["id"]
        self.assertEqual(self.call("/v1/avatar", {"data": base64.b64encode(jpg).decode()}, ta)[0], 200)
        self.assertEqual(self.call("/v1/push/key", token=ta)[0], 200)
        p256dh_plain = base64.urlsafe_b64encode(b"\x04" + bytes(range(64))).decode().rstrip("=")
        auth_plain = base64.urlsafe_b64encode(bytes(range(16))).decode().rstrip("=")
        ep = "https://fcm.googleapis.com/fcm/send/mig-sub-001"
        req = Request(
            self.url + "/v1/push/subscribe",
            data=json.dumps({"endpoint": ep, "keys": {"p256dh": p256dh_plain, "auth": auth_plain}}).encode(),
            headers={"Authorization": "Bearer " + ta, "Content-Type": "application/json", "X-FamilyChat-Web": "1", "Sec-Fetch-Site": "same-origin"},
        )
        with urlopen(req, timeout=15) as resp:
            self.assertEqual(resp.status, 200)

        st_pre = server.encryption_status()
        self.assertFalse(st_pre["vault_active"])
        self.assertEqual(st_pre["tables"]["messages"]["plaintext"], 2)
        self.assertEqual(st_pre["tables"]["messages"]["encrypted"], 0)

        # 2. Ativar cofre -> modo híbrido (lê legado + grava novo cifrado)
        key_path, _ = self._write_key_file("mig.key", mode=0o600)
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"] = str(key_path)
        server.init()
        self.assertIsNotNone(server.VAULT)
        st, r_new = self.call("/v1/send", {"target": b, "body": "Mensagem nova já cifrada", "client_id": "mig-new-0001"}, ta)
        self.assertEqual(st, 200)
        new_mid = r_new["id"]
        st, hist_hyb = self.call("/v1/history", {"target": b}, ta)
        self.assertEqual([m["body"] for m in hist_hyb["messages"]], ["Mensagem legada em claro", "Foto legada", "Mensagem nova já cifrada"])

        # 3. 1ª migração (batch_size=10)
        res1 = server.migrate_encryption(batch_size=10)
        self.assertTrue(res1["vault_active"])
        self.assertIsNotNone(res1["migrated_at"])
        self.assertEqual(res1["tables"]["messages"]["migrated"], 2)
        self.assertEqual(res1["tables"]["messages"]["already_encrypted"], 1)
        self.assertEqual(res1["tables"]["attachments"]["migrated"], 1)
        self.assertEqual(res1["tables"]["avatars"]["migrated"], 1)
        self.assertEqual(res1["tables"]["push_keys"]["migrated"], 1)
        self.assertEqual(res1["tables"]["push_subscriptions"]["migrated"], 1)

        # 4. 2ª migração idempotente
        res2 = server.migrate_encryption()
        for tbl in ("push_keys", "push_subscriptions", "messages", "attachments", "avatars"):
            self.assertEqual(res2["tables"][tbl]["migrated"], 0, tbl)
        self.assertEqual(res2["tables"]["messages"]["already_encrypted"], 3)

        st_post = server.encryption_status()
        self.assertTrue(st_post["vault_active"])
        self.assertEqual(st_post["key_id_prefix"], server.VAULT.key_id_prefix)
        for tbl in ("push_keys", "push_subscriptions", "messages", "attachments", "avatars"):
            self.assertEqual(st_post["tables"][tbl]["plaintext"], 0, tbl)

        # Leitura íntegra após migração
        st, hist_post = self.call("/v1/history", {"target": b}, ta)
        self.assertEqual(st, 200)
        self.assertEqual([m["id"] for m in hist_post["messages"]], [leg_mid, img_mid, new_mid])
        self.assertEqual(self.call("/v1/media", {"id": img_mid}, tb)[1]["data"], base64.b64encode(jpg).decode())

        # 5. Backup verificado funciona sobre banco cifrado (sem depender de cofre)
        bdir = Path(self.tmp.name) / "backups"
        snap = verified_backup(server.DB, bdir, encrypt=False)
        self.assertTrue(snap.is_file())

        # 6. Startup fail-closed: chave ausente, chave errada, FAMILYCHAT_REQUIRE_VAULT=1
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"] = str(Path(self.tmp.name) / "absent.key")
        with self.assertRaises(vault_mod.VaultKeyMissingError):
            server.init()

        wrong_key_path, _ = self._write_key_file("wrong.key", mode=0o600)
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"] = str(wrong_key_path)
        with self.assertRaises(vault_mod.VaultKeyMismatchError):
            server.init()

        # Banco novo com FAMILYCHAT_REQUIRE_VAULT=1 e chave ausente -> VaultKeyMissingError
        server.DB = Path(self.tmp.name) / "fresh_req.sqlite"
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"] = str(Path(self.tmp.name) / "absent.key")
        os.environ["FAMILYCHAT_REQUIRE_VAULT"] = "1"
        with self.assertRaises(vault_mod.VaultKeyMissingError):
            server.init()

    def test_v180_e2ee_keys_messages_media_edit_forward_pin_delete_search_and_zero_plaintext(self):
        import base64
        import hashlib
        import hmac as py_hmac
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        from backup import verified_backup

        # Ativa também o Cofre Nível 2 para provar que mesmo decifrando Nível 2 o servidor não vê claro
        key_path, _ = self._write_key_file("v180_master.key", mode=0o600)
        os.environ["FAMILYCHAT_MASTER_KEY_FILE"] = str(key_path)
        server.init()
        self.assertIsNotNone(server.VAULT)

        def b64u_enc(raw):
            return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")

        def b64u_dec(s):
            return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))

        def gen_dev():
            priv = ec.generate_private_key(ec.SECP256R1())
            spki = priv.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            return priv, spki, b64u_enc(spki), hashlib.sha256(spki).hexdigest()[:32]

        def hkdf32(ikm, salt, info):
            prk = py_hmac.new(salt, ikm, hashlib.sha256).digest()
            return py_hmac.new(prk, info + b"\x01", hashlib.sha256).digest()

        def e2ee_encrypt(sender_uid, target, cid, media_kind, text, media_bytes, devices):
            dek = os.urandom(32)
            msg_iv = os.urandom(12)
            if media_kind == "image":
                payload = {"v": 1, "t": "image", "b": text, "m": "image/jpeg"}
            elif media_kind == "audio":
                payload = {"v": 1, "t": "audio", "b": "", "m": "audio/mp4"}
            else:
                payload = {"v": 1, "t": "text", "b": text}
            aad_kind = media_kind or "text"
            msg_aad = f"fc-e2ee-v1|msg|{sender_uid}|{target}|{cid}|{aad_kind}".encode("utf-8")
            ct = AESGCM(dek).encrypt(msg_iv, json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8"), msg_aad)
            body = "e2ee1:" + b64u_enc(msg_iv) + "." + b64u_enc(ct)
            media_b64 = None
            if media_kind and media_bytes is not None:
                m_iv = os.urandom(12)
                m_aad = f"fc-e2ee-v1|media|{sender_uid}|{target}|{cid}|{media_kind}".encode("utf-8")
                m_ct = AESGCM(dek).encrypt(m_iv, media_bytes, m_aad)
                media_b64 = base64.b64encode(b"E2E1" + m_iv + m_ct).decode("ascii")
            epk_priv = ec.generate_private_key(ec.SECP256R1())
            epk_spki = epk_priv.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            envs = {}
            for d in devices:
                peer_spki = b64u_dec(d["pub_spki"])
                peer_pub = serialization.load_der_public_key(peer_spki)
                shared = epk_priv.exchange(ec.ECDH(), peer_pub)
                salt = hashlib.sha256(epk_spki + peer_spki).digest()
                kek = hkdf32(shared, salt, f"fc-e2ee-v1|wrap|{d['kid']}".encode("utf-8"))
                w_iv = os.urandom(12)
                w_aad = f"fc-e2ee-v1|dek|{sender_uid}|{target}|{cid}|{d['kid']}".encode("utf-8")
                w_ct = AESGCM(kek).encrypt(w_iv, dek, w_aad)
                envs[str(d["sid"])] = {"kid": d["kid"], "w": b64u_enc(w_iv + w_ct)}
            return body, {"v": 1, "epk": b64u_enc(epk_spki), "envelopes": envs}, media_b64

        def e2ee_decrypt(priv, spki, kid, sender_uid, target, cid, media_kind, body, e2ee_info):
            epk_spki = b64u_dec(e2ee_info["epk"])
            shared = priv.exchange(ec.ECDH(), serialization.load_der_public_key(epk_spki))
            kek = hkdf32(shared, hashlib.sha256(epk_spki + spki).digest(), f"fc-e2ee-v1|wrap|{kid}".encode("utf-8"))
            w_raw = b64u_dec(e2ee_info["w"])
            dek = AESGCM(kek).decrypt(w_raw[:12], w_raw[12:], f"fc-e2ee-v1|dek|{sender_uid}|{target}|{cid}|{kid}".encode("utf-8"))
            iv_s, ct_s = body[6:].split(".", 1)
            pt = AESGCM(dek).decrypt(b64u_dec(iv_s), b64u_dec(ct_s), f"fc-e2ee-v1|msg|{sender_uid}|{target}|{cid}|{media_kind or 'text'}".encode("utf-8"))
            return json.loads(pt.decode("utf-8")), dek

        a, ta = self.account("e2ee-a@example.com", "Ana")
        b, tb = self.account("e2ee-b@example.com", "Bruno")

        # /v1/me retorna sid, e2ee_supported=True, has_device_key=False inicialmente
        st, me_a = self.call("/v1/me", token=ta)
        self.assertEqual(st, 200)
        self.assertTrue(me_a["e2ee_supported"])
        self.assertFalse(me_a["has_device_key"])
        self.assertIsNone(me_a["kid"])
        self.assertGreater(me_a["sid"], 0)

        # Publicar chave inválida -> 400
        self.assertEqual(self.call("/v1/keys/publish", {"pub_spki": "invalida"}, ta)[0], 400)
        self.assertEqual(self.call("/v1/keys/publish", {"pub_spki": "A" * 122}, ta)[0], 400)

        # Publicar chaves válidas de Ana e Bruno
        priv_a, spki_a, pub_a, kid_a = gen_dev()
        priv_b, spki_b, pub_b, kid_b = gen_dev()
        st, pa = self.call("/v1/keys/publish", {"pub_spki": pub_a}, ta)
        self.assertEqual(st, 200)
        self.assertEqual(pa["kid"], kid_a)

        # Antes de Bruno publicar, GET /v1/keys lista Bruno em unencrypted_members
        st, keys_before = self.call(f"/v1/keys?target={b}", token=ta)
        self.assertEqual(st, 200)
        self.assertEqual([u["uid"] for u in keys_before["unencrypted_members"]], [b])

        st, pb = self.call("/v1/keys/publish", {"pub_spki": pub_b}, tb)
        self.assertEqual(st, 200)
        self.assertEqual(pb["kid"], kid_b)

        # /v1/sessions mostra has_e2ee=True e kid
        st, sess_a = self.call("/v1/sessions", token=ta)
        self.assertEqual(st, 200)
        self.assertTrue(sess_a["sessions"][0]["has_e2ee"])
        self.assertEqual(sess_a["sessions"][0]["kid"], kid_a)

        # Agora GET /v1/keys tem 0 unencrypted_members e 2 devices
        st, keys_ab = self.call(f"/v1/keys?target={b}", token=ta)
        self.assertEqual(st, 200)
        self.assertEqual(keys_ab["unencrypted_members"], [])
        self.assertEqual(len(keys_ab["devices"]), 2)

        # Bloqueio: body começando com e2ee1: sem objeto e2ee -> 400
        self.assertEqual(self.call("/v1/send", {"target": b, "body": "e2ee1:forjado", "client_id": "bad-e2ee-0001"}, ta)[0], 400)

        # Envio E2EE de texto + pedido importante
        secret_text = "SegredoPontaAPonta-XYZ-9988"
        cid1 = "e2ee-cid-0001"
        body1, e2ee1, _ = e2ee_encrypt(a, b, cid1, None, secret_text, None, keys_ab["devices"])
        st, s1 = self.call("/v1/send", {"target": b, "body": body1, "important": True, "client_id": cid1, "e2ee": e2ee1}, ta)
        self.assertEqual(st, 200)
        mid1 = s1["id"]

        # Envio E2EE de imagem com legenda
        secret_caption = "LegendaSecretaFoto-7744"
        secret_jpg = b"\xff\xd8\xff\xe0SECRETJPEGPIXELS9999\xff\xd9"
        cid2 = "e2ee-cid-0002"
        body2, e2ee2, media2_b64 = e2ee_encrypt(a, b, cid2, "image", secret_caption, secret_jpg, keys_ab["devices"])
        st, s2 = self.call("/v1/send", {"target": b, "body": body2, "media_kind": "image", "media": media2_b64, "client_id": cid2, "e2ee": e2ee2}, ta)
        self.assertEqual(st, 200)
        mid2 = s2["id"]

        # Bruno lê /v1/history, /v1/conversations, /v1/pending-replies, /v1/reply-requests, /v1/events e /v1/media
        st, hist_b = self.call("/v1/history", {"target": a}, tb)
        self.assertEqual(st, 200)
        m1_b = next(m for m in hist_b["messages"] if m["id"] == mid1)
        dec1, _ = e2ee_decrypt(priv_b, spki_b, kid_b, a, b, cid1, None, m1_b["body"], m1_b["e2ee"])
        self.assertEqual(dec1["b"], secret_text)

        st, med_b = self.call("/v1/media", {"id": mid2}, tb)
        self.assertEqual(st, 200)
        self.assertEqual(med_b["client_id"], cid2)
        self.assertIn("e2ee", med_b)
        m2_b = next(m for m in hist_b["messages"] if m["id"] == mid2)
        dec2, dek2 = e2ee_decrypt(priv_b, spki_b, kid_b, a, b, cid2, "image", m2_b["body"], m2_b["e2ee"])
        self.assertEqual(dec2["b"], secret_caption)
        raw_env = base64.b64decode(med_b["data"])
        self.assertTrue(raw_env.startswith(b"E2E1"))
        plain_jpg = AESGCM(dek2).decrypt(raw_env[4:16], raw_env[16:], f"fc-e2ee-v1|media|{a}|{b}|{cid2}|image".encode("utf-8"))
        self.assertEqual(plain_jpg, secret_jpg)

        # /v1/pending-replies, /v1/reply-requests, /v1/events e /v1/conversations incluem client_id e e2ee
        st, pend = self.call("/v1/pending-replies", token=tb)
        self.assertEqual(st, 200)
        self.assertEqual(pend["pending"][0]["client_id"], cid1)
        self.assertIn("e2ee", pend["pending"][0])
        st, reqs = self.call("/v1/reply-requests", token=tb)
        self.assertEqual(st, 200)
        self.assertIn("e2ee", reqs["received"][0])
        st, convs = self.call("/v1/conversations", token=tb)
        self.assertEqual(st, 200)
        conv_a = next(x for x in convs["conversations"] if x["id"] == a)
        self.assertIn("e2ee", conv_a["last"])
        st, evs = self.call("/v1/events?after=0", token=tb)
        self.assertEqual(st, 200)
        self.assertTrue(any(e["id"] == mid1 and "e2ee" in e for e in evs["events"]))

        # Citação de mensagem E2EE não trunca ciphertext e inclui reply_e2ee
        cid_rep = "e2ee-cid-rep1"
        body_rep, e2ee_rep, _ = e2ee_encrypt(b, a, cid_rep, None, "Respondendo segredo", None, keys_ab["devices"])
        st, s_rep = self.call("/v1/send", {"target": a, "body": body_rep, "reply": mid1, "client_id": cid_rep, "e2ee": e2ee_rep}, tb)
        self.assertEqual(st, 200)
        st, hist_rep = self.call("/v1/history", {"target": b}, ta)
        rep_row = next(m for m in hist_rep["messages"] if m["id"] == s_rep["id"])
        self.assertEqual(rep_row["reply_preview"], body1)
        self.assertIn("reply_e2ee", rep_row)

        # Pin de mensagem E2EE retorna preview fallback seguro + e2ee
        st, pin_res = self.call("/v1/pin", {"id": mid1}, ta)
        self.assertEqual(st, 200)
        self.assertEqual(pin_res["pinned"]["preview"], "🔒 Mensagem criptografada")
        self.assertIn("e2ee", pin_res["pinned"])

        # Edit E2EE: sem e2ee -> 400; com e2ee -> 200
        self.assertEqual(self.call("/v1/edit", {"id": mid1, "body": "tentativa em claro"}, ta)[0], 400)
        edited_text = "SegredoEditado-5566"
        body1_ed, e2ee1_ed, _ = e2ee_encrypt(a, b, cid1, None, edited_text, None, keys_ab["devices"])
        st, ed_res = self.call("/v1/edit", {"id": mid1, "body": body1_ed, "e2ee": e2ee1_ed}, ta)
        self.assertEqual(st, 200)
        dec_ed, _ = e2ee_decrypt(priv_a, spki_a, kid_a, a, b, cid1, None, ed_res["body"], ed_res["e2ee"])
        self.assertEqual(dec_ed["b"], edited_text)

        # Forward E2EE: sem e2ee -> 400; com e2ee -> 200
        self.assertEqual(self.call("/v1/forward", {"source_id": mid1, "target": 0, "client_id": "e2ee-fwd-bad1"}, ta)[0], 400)
        cid_fwd = "e2ee-fwd-ok01"
        body_fwd, e2ee_fwd, _ = e2ee_encrypt(a, 0, cid_fwd, None, edited_text, None, keys_ab["devices"])
        st, fwd_res = self.call("/v1/forward", {"source_id": mid1, "target": 0, "client_id": cid_fwd, "body": body_fwd, "e2ee": e2ee_fwd}, ta)
        self.assertEqual(st, 200)
        self.assertGreater(fwd_res["id"], 0)

        # /v1/search ignora mensagens e2ee1: (nem busca por "e2ee1" nem por texto secreto retorna)
        st, srch1 = self.call("/v1/search", {"target": b, "query": "e2ee1"}, ta)
        self.assertEqual(st, 200)
        self.assertEqual(srch1["messages"], [])
        st, srch2 = self.call("/v1/search", {"target": b, "query": "SegredoEditado"}, ta)
        self.assertEqual(st, 200)
        self.assertEqual(srch2["messages"], [])

        # Prova zero-plaintext no SQLite cru E mesmo após decifrar a camada Nível 2 (cofre)
        with server.db() as conn:
            for row in conn.execute("SELECT id,body FROM messages").fetchall():
                raw_b = row["body"]
                self.assertNotIn("Segredo", raw_b)
                dec_l2 = server.dec_text(raw_b, "messages", "body", row["id"])
                self.assertNotIn("Segredo", dec_l2)
                self.assertNotIn("LegendaSecretaFoto", dec_l2)
            for row in conn.execute("SELECT mid,content FROM attachments").fetchall():
                self.assertNotIn(b"SECRETJPEGPIXELS", row["content"])
                dec_blob_l2 = server.dec_blob(row["content"], "attachments", "content", row["mid"])
                self.assertNotIn(b"SECRETJPEGPIXELS", dec_blob_l2)

        # Delete limpa e2ee_messages e e2ee_envelopes
        self.assertEqual(self.call("/v1/delete", {"id": mid1}, ta)[0], 200)
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM e2ee_messages WHERE mid=?", (mid1,)).fetchone()[0], 0)
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM e2ee_envelopes WHERE mid=?", (mid1,)).fetchone()[0], 0)

        # Nova sessão sem envelope recebe missing_key=True; revogar sessão apaga device_keys e envelopes em cascata
        _, tb2 = self.call("/v1/login", {"email": "e2ee-b@example.com", "password": "test-password-123"}, None)
        st, hist_b2 = self.call("/v1/history", {"target": a}, tb2["token"])
        self.assertEqual(st, 200)
        m2_b2 = next(m for m in hist_b2["messages"] if m["id"] == mid2)
        self.assertTrue(m2_b2["e2ee"].get("missing_key"))

        self.assertEqual(self.call("/v1/logout", {}, tb)[0], 200)
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM device_keys WHERE session=?", (server.digest(tb),)).fetchone()[0], 0)
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM e2ee_envelopes WHERE session=?", (server.digest(tb),)).fetchone()[0], 0)

        # Backup verificado íntegro com as 3 novas tabelas satélites
        bdir = Path(self.tmp.name) / "backups_v180"
        snap = verified_backup(server.DB, bdir, encrypt=False)
        self.assertTrue(snap.is_file())

    def test_v180_e2ee_rejects_envelope_for_outsider_in_private_chat(self):
        import base64
        import hashlib
        import hmac as py_hmac
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM

        def b64u_enc(raw):
            return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")

        def b64u_dec(s):
            return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))

        def gen_dev():
            priv = ec.generate_private_key(ec.SECP256R1())
            spki = priv.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            return b64u_enc(spki), hashlib.sha256(spki).hexdigest()[:32]

        def hkdf32(ikm, salt, info):
            prk = py_hmac.new(salt, ikm, hashlib.sha256).digest()
            return py_hmac.new(prk, info + b"\x01", hashlib.sha256).digest()

        def build_e2ee(sender_uid, target, cid, text, devices):
            dek = os.urandom(32)
            msg_iv = os.urandom(12)
            payload = {"v": 1, "t": "text", "b": text}
            msg_aad = f"fc-e2ee-v1|msg|{sender_uid}|{target}|{cid}|text".encode("utf-8")
            ct = AESGCM(dek).encrypt(msg_iv, json.dumps(payload, separators=(",", ":")).encode("utf-8"), msg_aad)
            body = "e2ee1:" + b64u_enc(msg_iv) + "." + b64u_enc(ct)
            epk_priv = ec.generate_private_key(ec.SECP256R1())
            epk_spki = epk_priv.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            envs = {}
            for d in devices:
                peer_spki = b64u_dec(d["pub_spki"])
                shared = epk_priv.exchange(ec.ECDH(), serialization.load_der_public_key(peer_spki))
                salt = hashlib.sha256(epk_spki + peer_spki).digest()
                kek = hkdf32(shared, salt, f"fc-e2ee-v1|wrap|{d['kid']}".encode("utf-8"))
                w_iv = os.urandom(12)
                w_aad = f"fc-e2ee-v1|dek|{sender_uid}|{target}|{cid}|{d['kid']}".encode("utf-8")
                w_ct = AESGCM(kek).encrypt(w_iv, dek, w_aad)
                envs[str(d["sid"])] = {"kid": d["kid"], "w": b64u_enc(w_iv + w_ct)}
            return body, {"v": 1, "epk": b64u_enc(epk_spki), "envelopes": envs}

        a, ta = self.account("outsider-a@example.com", "Ana")
        b, tb = self.account("outsider-b@example.com", "Bruno")
        c_uid, tc = self.account("outsider-c@example.com", "Carlos")

        for tok in (ta, tb, tc):
            spki_b64, _ = gen_dev()
            st, _ = self.call("/v1/keys/publish", {"pub_spki": spki_b64}, tok)
            self.assertEqual(st, 200)

        st, keys_ab = self.call(f"/v1/keys?target={b}", None, ta)
        self.assertEqual(st, 200)
        st, keys_all = self.call("/v1/keys?target=0", None, ta)
        self.assertEqual(st, 200)
        dev_c = next(d for d in keys_all["devices"] if d["uid"] == c_uid)

        # 1. /v1/send em conversa privada A<->B contendo envelope para sid de C -> HTTP 400 e nada persistido
        bad_cid = "e2ee-outsider-send-1"
        body_bad, e2ee_bad = build_e2ee(a, b, bad_cid, "Segredo vazado", [*keys_ab["devices"], dev_c])
        st, _ = self.call("/v1/send", {"target": b, "body": body_bad, "client_id": bad_cid, "e2ee": e2ee_bad}, ta)
        self.assertEqual(st, 400)
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM messages WHERE client_id=?", (bad_cid,)).fetchone()[0], 0)
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM e2ee_envelopes WHERE session=?", (server.digest(tc),)).fetchone()[0], 0)

        # Envio legítimo A<->B (sem C) -> HTTP 200
        ok_cid = "e2ee-outsider-ok-001"
        body_ok, e2ee_ok = build_e2ee(a, b, ok_cid, "Segredo legitimo", keys_ab["devices"])
        st, sent = self.call("/v1/send", {"target": b, "body": body_ok, "client_id": ok_cid, "e2ee": e2ee_ok}, ta)
        self.assertEqual(st, 200)
        mid = sent["id"]

        # 2. /v1/edit da mensagem privada A<->B tentando incluir sid de C -> HTTP 400 e envelope de C não persistido
        body_edit_bad, e2ee_edit_bad = build_e2ee(a, b, ok_cid, "Edit vazado", [*keys_ab["devices"], dev_c])
        st, _ = self.call("/v1/edit", {"id": mid, "body": body_edit_bad, "e2ee": e2ee_edit_bad}, ta)
        self.assertEqual(st, 400)
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM e2ee_envelopes WHERE session=?", (server.digest(tc),)).fetchone()[0], 0)

        # 3. /v1/forward para conversa privada A<->B tentando incluir sid de C -> HTTP 400 e não persistido
        fwd_bad_cid = "e2ee-outsider-fwd-01"
        body_fwd_bad, e2ee_fwd_bad = build_e2ee(a, b, fwd_bad_cid, "Fwd vazado", [*keys_ab["devices"], dev_c])
        st, _ = self.call("/v1/forward", {"source_id": mid, "target": b, "client_id": fwd_bad_cid, "body": body_fwd_bad, "e2ee": e2ee_fwd_bad}, ta)
        self.assertEqual(st, 400)
        with server.db() as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM messages WHERE client_id=?", (fwd_bad_cid,)).fetchone()[0], 0)
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM e2ee_envelopes WHERE session=?", (server.digest(tc),)).fetchone()[0], 0)

if __name__=="__main__": unittest.main()
