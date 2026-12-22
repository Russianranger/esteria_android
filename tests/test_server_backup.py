"""The database update path against a real local MySQL: setup, update, undo, backup and restore.

Skipped where MySQL 8.0 is not installed. dbimport is tests/fake_dbimport.py; the real one runs in the
robot player workflow. Everything else (the app's bootstrap, service, realm, account and backup
helpers) is the code the app runs on the device.
"""
import contextlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import unittest.mock

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'runtime'))
import esteria_server as helper  # noqa: E402
import mysql_bootstrap as db  # noqa: E402
import mysql_service as service  # noqa: E402
import provision_local_account as account  # noqa: E402
import provision_local_realm as realm  # noqa: E402
import server_backup as backup  # noqa: E402
import server_recipe as recipes  # noqa: E402

MYSQLD = Path('/usr/sbin/mysqld')


def installed_version():
    try:
        found = re.search(r'\bVer (8\.0\.\S+)', subprocess.run([str(MYSQLD), '--no-defaults', '--version'], capture_output=True, text=True,
                                                                timeout=20).stdout)
        return found[1] if found and Path('/usr/bin/mysqldump').is_file() and Path('/usr/bin/mysql').is_file() else None
    except (OSError, subprocess.SubprocessError):
        return None


VERSION = installed_version()
OLD, NEW = 'a' * 40, 'b' * 40
UPDATES = ('CREATE TABLE updates (name varchar(200) NOT NULL PRIMARY KEY, hash char(40), state varchar(20), '
           'timestamp timestamp DEFAULT CURRENT_TIMESTAMP, speed int unsigned DEFAULT 0);\n')
AUTH = UPDATES + """INSERT INTO updates (name) VALUES ('base_auth');
CREATE TABLE account (id int unsigned NOT NULL AUTO_INCREMENT PRIMARY KEY, username varchar(32) NOT NULL DEFAULT '' UNIQUE,
 salt binary(32) NOT NULL, verifier binary(32) NOT NULL, email varchar(255) DEFAULT '', reg_mail varchar(255) DEFAULT '',
 joindate timestamp DEFAULT CURRENT_TIMESTAMP, expansion tinyint unsigned DEFAULT 2) AUTO_INCREMENT=506;
INSERT INTO account (id, username, salt, verifier) VALUES (1, 'ADMIN', REPEAT('a', 32), REPEAT('b', 32));
CREATE TABLE account_access (id int unsigned NOT NULL, gmlevel tinyint unsigned NOT NULL, PRIMARY KEY (id));
CREATE TABLE rbac_account_permissions (accountId int unsigned NOT NULL PRIMARY KEY);
CREATE TABLE account_banned (id int unsigned NOT NULL PRIMARY KEY);
CREATE TABLE account_muted (guid int unsigned NOT NULL PRIMARY KEY);
CREATE TABLE realmcharacters (realmid int unsigned NOT NULL, acctid int unsigned NOT NULL, numchars tinyint unsigned NOT NULL DEFAULT 0,
 PRIMARY KEY (realmid, acctid));
CREATE TABLE realmlist (id int unsigned NOT NULL AUTO_INCREMENT PRIMARY KEY, name varchar(32) NOT NULL DEFAULT '' UNIQUE,
 address varchar(255) NOT NULL DEFAULT '127.0.0.1', localAddress varchar(255) NOT NULL DEFAULT '127.0.0.1',
 localSubnetMask varchar(255) NOT NULL DEFAULT '255.255.255.0', port smallint unsigned NOT NULL DEFAULT 8085, icon tinyint DEFAULT 0,
 flag tinyint DEFAULT 2, timezone tinyint DEFAULT 0, allowedSecurityLevel tinyint DEFAULT 0, population float DEFAULT 0,
 gamebuild int unsigned NOT NULL DEFAULT 12340);
INSERT INTO realmlist (id, name) VALUES (1, 'AzerothCore');
"""
CHARACTERS = UPDATES + """INSERT INTO updates (name) VALUES ('base_characters');
CREATE TABLE characters (guid int unsigned NOT NULL PRIMARY KEY, account int unsigned NOT NULL, name varchar(12) NOT NULL,
 race tinyint unsigned NOT NULL, class tinyint unsigned NOT NULL, level tinyint unsigned NOT NULL, money int unsigned NOT NULL DEFAULT 0,
 totaltime int unsigned NOT NULL DEFAULT 0);
CREATE TABLE account_data (accountId int unsigned NOT NULL PRIMARY KEY, data blob);
CREATE TABLE account_instance_times (accountId int unsigned NOT NULL PRIMARY KEY);
CREATE TABLE account_tutorial (accountId int unsigned NOT NULL PRIMARY KEY);
"""
WORLD = UPDATES + """INSERT INTO updates (name) VALUES ('base_world');
CREATE TABLE creature_template (entry int unsigned NOT NULL PRIMARY KEY, name varchar(100));
INSERT INTO creature_template VALUES (1, 'Waypoint');
CREATE TRIGGER shim BEFORE INSERT ON creature_template FOR EACH ROW SET NEW.name = COALESCE(NEW.name, 'unnamed');
"""


@unittest.skipUnless(VERSION and shutil.disk_usage('/tmp').free > 2 << 30, 'MySQL 8.0 is not installed here')
class ServerDatabaseTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='azm-db-', dir='/tmp'); self.addCleanup(self.temporary.cleanup)
        self.work = Path(self.temporary.name).resolve() / 'w'; self.work.mkdir(mode=0o700)
        self.state = self.work / 'state'; self.state.mkdir(mode=0o700)
        self.programs, self.content = self.work.parent / 'programs', self.work.parent / 'content'
        self.recipe = recipes.repository_recipe('azerothcore')
        for name in ('authserver', 'worldserver', 'dbimport'):
            self.write(self.programs / f'etc/{name}.conf.dist', 'LoginDatabaseInfo = "x"\nUpdates.EnableDatabases = 0\n')
        shutil.copy(ROOT / 'tests/fake_dbimport.py', self.write(self.programs / 'bin/dbimport', ''))
        os.chmod(self.programs / 'bin/dbimport', 0o755)
        for name, text in (('db_auth', AUTH), ('db_characters', CHARACTERS), ('db_world', WORLD)):
            self.write(self.content / 'data/sql/base' / name / 'all.sql', text)
        self.release(OLD)
        for patch in (unittest.mock.patch.object(helper, 'PROGRAMS', self.programs), unittest.mock.patch.object(helper, 'CONTENT', self.content)):
            patch.start(); self.addCleanup(patch.stop)
        db.read_secret(self.state / 'accounts/database-secret', create=True)
        self.output = io.StringIO()
        db.initialize(MYSQLD, helper.MYSQL, self.state, VERSION)

    @staticmethod
    def write(path, text):
        path.parent.mkdir(parents=True, exist_ok=True); path.write_text(text); return path

    def release(self, revision, **updates):
        """What installing another server build does: new programs, new content."""
        self.write(self.programs / 'provenance/server.json', json.dumps(dict(formatVersion=1, serverCommit=revision, questLogSlots=25)))
        self.selection = recipes.Selection(self.recipe, revision)
        for name, text in updates.items():
            database, _, file = name.partition('__')
            self.write(self.content / 'data/sql/updates' / database / (file + '.sql'), text)

    @contextlib.contextmanager
    def mysql(self):
        """The app's own database service, as the device starts it."""
        session = Path(tempfile.mkdtemp(prefix='session-', dir=self.work)); read, write = os.pipe(); failures = []

        def serve():
            try:
                service.serve(self.state, session, helper.MYSQL, MYSQLD, VERSION, '1' * 32, read, startup_timeout=60)
            except BaseException as error:  # noqa: BLE001 - reported below
                failures.append(error)
        thread = threading.Thread(target=serve); thread.start()
        try:
            deadline = time.monotonic() + 60
            while not (session / 'ready.json').exists():
                self.assertTrue(thread.is_alive() and time.monotonic() < deadline, failures)
                time.sleep(0.05)
            yield
        finally:
            os.close(write); thread.join(60)
            self.assertFalse(thread.is_alive()); self.assertEqual(failures, [])

    def run_helper(self, function, *arguments, **named):
        with contextlib.redirect_stdout(self.output):
            return function(*arguments, **named)

    def database(self):
        with self.mysql():
            return self.run_helper(helper.setup_database, self.state, None, VERSION, 300, self.selection)

    def guard(self, action, operation=None, target=None):
        return self.run_helper(helper.guard_command, self.state, action, operation, target)

    def rows(self, sql):
        with helper.connected(self.state, None) as (connection, _, _):
            return connection.query(sql)

    def play(self):
        """What a session leaves behind: a character on the app's account, and a random bot."""
        with self.mysql():
            mine = json.loads((self.state / 'accounts/local-player.json').read_text())['accountId']
            self.rows(f"INSERT INTO acore_characters.characters VALUES (1, {mine}, 'Thorwynn', 1, 2, 23, 40312, 86400)")
            self.rows("INSERT INTO acore_auth.account (id, username, salt, verifier) VALUES (900, 'RNDBOT1', REPEAT('c', 32), REPEAT('d', 32))")
            self.rows("INSERT INTO acore_characters.characters VALUES (2, 900, 'Botty', 3, 4, 80, 0, 0)")
            self.rows("INSERT INTO acore_characters.characters VALUES (3, 1, 'Seedling', 2, 1, 80, 5, 9)")
        return mine

    def test_a_server_update_moves_everything_forward_and_a_failed_one_moves_nothing(self):
        first = self.database()
        self.assertEqual((first['operation'], first['serverRevision'], first['account']), ('created', OLD, 'created-owned-account'))
        self.assertFalse((self.state / 'database-import.json').exists())
        self.assertEqual([path.name for path in (self.state / 'database').glob('binlog.*')], [])
        mine = self.play()
        self.assertEqual(self.database()['operation'], 'already-prepared')
        journal = (self.state / 'accounts/local-player.json').read_bytes()

        # A new release whose second world update is broken after its first statement.
        self.release(NEW, db_characters__c1='ALTER TABLE characters ADD COLUMN honor int unsigned NOT NULL DEFAULT 7;',
                     db_world__w1='INSERT INTO creature_template (entry) VALUES (2);',
                     db_world__w2='CREATE TABLE half_done (id int); INSERT INTO missing_table VALUES (1);')
        with self.mysql(), self.assertRaisesRegex(helper.Failure, 'only behind an undo copy'):
            self.run_helper(helper.setup_database, self.state, None, VERSION, 300, self.selection)
        begun = self.guard('begin', 'update', NEW)
        self.assertEqual(begun['phase'], 'pending')
        with self.assertRaisesRegex(helper.Failure, "db_world/w2.sql line 1: Table 'acore_world.missing_table' doesn't exist") as failed:
            self.database()
        self.assertNotIn('esteria;', str(failed.exception))
        self.assertIn('w2.sql', (self.state / 'logs/servers/dbimport-failed.log').read_text())
        with self.assertRaisesRegex(backup.BackupError, 'must be undone first'):
            self.guard('begin', 'update', NEW)
        self.assertEqual(self.guard('rollback')['operation'], 'update')
        self.assertEqual(self.guard('status'), dict(phase='none'))
        self.assertEqual((self.state / 'accounts/local-player.json').read_bytes(), journal)
        self.assertEqual(helper.database_receipt(self.state)['serverRevision'], OLD)
        with self.mysql():
            self.assertEqual(self.rows('SELECT COUNT(*) FROM acore_world.creature_template'), ['1'])
            self.assertEqual(self.rows("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_NAME='half_done'"), ['0'])
            self.assertEqual(self.rows("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE COLUMN_NAME='honor'"), ['0'])
            self.assertEqual(self.rows('SELECT name FROM acore_characters.characters ORDER BY guid'), ['Thorwynn', 'Botty', 'Seedling'])

        # The next release fixes the file.
        self.write(self.content / 'data/sql/updates/db_world/w2.sql', 'CREATE TABLE half_done (id int);')
        self.guard('begin', 'update', NEW)
        done = self.database()
        self.guard('finish')
        self.assertEqual((done['operation'], done['serverRevision'], done['account']), ('updated', NEW, 'verified-owned-account'))
        self.assertEqual(done['appliedUpdates'], dict(acore_auth=1, acore_characters=2, acore_world=3))
        self.assertEqual([(row['from'], row['to'], row['backup']) for row in done['history']], [(OLD, NEW, done['backup'])])
        intent = json.loads((self.state / 'accounts/local-player.json').read_text())
        self.assertEqual((intent['serverRevision'], intent['accountId'], intent['phase']), (NEW, mine, 'ready'))
        with self.mysql():
            self.assertEqual(self.rows('SELECT name, level, honor FROM acore_characters.characters WHERE guid=1'), ['Thorwynn\t23\t7'])
        self.assertEqual(self.database()['operation'], 'already-prepared')

        # Both attempts backed the characters up first; the preview names the owner's, not the bots.
        folders = sorted((self.state / 'backups').iterdir())
        self.assertEqual(len(folders), 2)
        manifest = backup.verify(self.state / 'backups' / done['backup'])
        self.assertEqual((manifest['reason'], manifest['serverRevision'], manifest['characterCount']), ('before-update', OLD, 3))
        self.assertEqual([(row['name'], row['level'], row['mine']) for row in manifest['characters']], [('Thorwynn', 23, True), ('Seedling', 80, False)])
        self.assertEqual(set(manifest['databases']), {'acore_auth', 'acore_characters'})
        # The copy stays until the servers have run on the new database.
        self.assertEqual(self.guard('status')['phase'], 'complete')
        self.assertTrue(backup.guard_discard(self.state)); self.assertFalse((self.state / 'update-undo').exists())
        self.assertNotIn('Thorwynn', self.output.getvalue())

    def test_a_restore_brings_an_old_backup_to_this_server_and_undoes_itself_when_it_cannot(self):
        self.database(); self.play()
        with self.mysql():
            saved = self.run_helper(helper.backup_database, self.state, None, VERSION, 'manual')
            self.assertEqual((saved['characterCount'], saved['accountCount']), (3, 3))
            self.rows("UPDATE acore_characters.characters SET level=1, name='Changed' WHERE guid=1")
        self.release(NEW, db_characters__c1='ALTER TABLE characters ADD COLUMN honor int unsigned NOT NULL DEFAULT 7;')
        self.guard('begin', 'update', NEW); self.database(); self.guard('finish')
        with self.mysql(), self.assertRaisesRegex(helper.Failure, 'only behind an undo copy'):
            self.run_helper(helper.restore_backup, self.state, None, VERSION, 300, self.selection, saved['id'])
        self.guard('begin', 'restore', NEW)
        with self.mysql():
            done = self.run_helper(helper.restore_backup, self.state, None, VERSION, 300, self.selection, saved['id'])
        self.guard('finish')
        with self.mysql():
            # The character as it was, in the table as this server wants it.
            self.assertEqual(self.rows('SELECT name, level, honor FROM acore_characters.characters WHERE guid=1'), ['Thorwynn\t23\t7'])
        self.assertEqual(self.database()['operation'], 'already-prepared')
        before = backup.read(self.state / 'backups' / done['savedFirst'])
        self.assertEqual((before['reason'], before['characters'][0]['name']), ('before-restore', 'Changed'))

        # A damaged backup changes nothing; neither does one from a server this one does not know.
        damaged = self.state / 'backups/20260101-000000-00000001'
        shutil.copytree(self.state / 'backups' / saved['id'], damaged)
        with (damaged / 'acore_characters.sql.gz').open('r+b') as stream:
            stream.seek(200); stream.write(b'\0\0\0')
        newer = self.state / 'backups/20260101-000000-00000002'
        with self.mysql():
            self.rows("INSERT INTO acore_characters.updates (name) VALUES ('from_the_future.sql')")
            future = self.run_helper(helper.backup_database, self.state, None, VERSION, 'manual')
            self.rows("DELETE FROM acore_characters.updates WHERE name='from_the_future.sql'")
        os.rename(self.state / 'backups' / future['id'], newer)
        for name, reason, error in ((damaged.name, 'missing or damaged', backup.BackupError), (newer.name, 'newer or different server', helper.Failure)):
            self.guard('begin', 'restore', NEW)
            with self.mysql(), self.assertRaisesRegex(error, reason):
                self.run_helper(helper.restore_backup, self.state, None, VERSION, 300, self.selection, name)
            self.guard('rollback')
            with self.mysql():
                self.assertEqual(self.rows('SELECT name, level, honor FROM acore_characters.characters WHERE guid=1'), ['Thorwynn\t23\t7'])
            self.assertEqual(self.database()['operation'], 'already-prepared')

    def test_a_finished_update_can_be_left_again_until_the_new_servers_ran(self):
        self.database(); self.play()
        self.release(NEW, db_world__w1='CREATE TABLE another (id int);')
        self.guard('begin', 'update', NEW); self.database(); self.guard('finish')
        self.assertEqual(helper.database_receipt(self.state)['serverRevision'], NEW)
        with self.assertRaisesRegex(backup.BackupError, 'nothing to undo'):
            self.guard('rollback')  # what a start does after an interruption never touches a finished update
        self.assertEqual(self.guard('revert')['operation'], 'update')
        self.assertEqual((helper.database_receipt(self.state)['serverRevision'], self.guard('status')), (OLD, dict(phase='none')))
        with self.mysql():
            self.assertEqual(self.rows("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_NAME='another'"), ['0'])
            self.assertEqual(self.rows('SELECT name FROM acore_characters.characters WHERE guid=1'), ['Thorwynn'])
        # Once the new servers ran there is no copy, and nothing to go back to.
        self.guard('begin', 'update', NEW); self.database(); self.guard('finish'); backup.guard_discard(self.state)
        with self.assertRaisesRegex(backup.BackupError, 'nothing to undo'):
            self.guard('revert')

    def test_an_interrupted_first_import_starts_over_and_an_interrupted_undo_continues(self):
        good = (self.content / 'data/sql/base/db_world/all.sql').read_text()
        self.write(self.content / 'data/sql/base/db_world/all.sql', good + 'INSERT INTO missing_table VALUES (1);')
        with self.assertRaisesRegex(helper.Failure, "db_world/all.sql line 6: Table 'acore_world.missing_table'"):
            self.database()
        self.assertEqual(json.loads((self.state / 'database-import.json').read_text())['phase'], 'importing')
        self.write(self.content / 'data/sql/base/db_world/all.sql', good)
        self.assertEqual(self.database()['operation'], 'created')
        self.assertIn('restarting-interrupted-import', self.output.getvalue())
        self.play()

        self.release(NEW, db_world__w1='CREATE TABLE another (id int);')
        self.guard('begin', 'update', NEW); self.database()
        # Android ends the app halfway through putting the old database back: before, between and after the moves.
        for moves in (0, 1, 2):
            real, count = os.rename, [0]

            def rename(source, target):
                if count[0] == moves and Path(source).name in ('database',):
                    raise KeyboardInterrupt
                count[0] += Path(source).name in ('database',)
                return real(source, target)
            with unittest.mock.patch.object(backup.os, 'rename', rename), contextlib.suppress(KeyboardInterrupt):
                self.guard('rollback')
            if not (self.state / 'update-undo/undo.json').exists():
                break
            self.assertEqual(self.guard('status')['phase'], 'rolling-back')
        self.guard('status')
        self.assertEqual(self.guard('status'), dict(phase='none'))
        self.assertEqual(helper.database_receipt(self.state)['serverRevision'], OLD)
        with self.mysql():
            self.assertEqual(self.rows("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_NAME='another'"), ['0'])
            self.assertEqual(self.rows('SELECT COUNT(*) FROM acore_characters.characters'), ['3'])

    def test_updates_that_came_too_early_wait_and_broken_module_content_is_left_out(self):
        module = 'modules/mod-one/data/sql/'
        self.release(OLD, db_world__a1="-- uses what b1 brings\nDELETE FROM creature_template WHERE entry=5;\nINSERT INTO creature_template VALUES (5, 'early');\n"
                                       "INSERT INTO later_table VALUES (1);",
                     db_world__b1='CREATE TABLE later_table (id int);')
        self.write(self.content / module / 'db-world/base/m1.sql', "DELETE FROM later_table WHERE id=2;\nINSERT INTO later_table VALUES (2);\nINSERT INTO creature_template VALUES (1, 'taken');")
        self.write(self.content / module / 'db-world/base/m2.sql', "ALTER TABLE creature_template COMMENT='half';\nINSERT INTO nowhere VALUES (1);")
        done = self.database()
        self.assertEqual(done['updatesOutOfOrder'], ['data/sql/updates/db_world/a1.sql'])
        self.assertEqual([(row['file'], row['line']) for row in done['updatesLeftOut']], [(module + 'db-world/base/m2.sql', 2), (module + 'db-world/base/m1.sql', 3)])
        self.assertIn("Duplicate entry '1'", done['updatesLeftOut'][1]['error'])
        with self.mysql():
            self.assertEqual(self.rows('SELECT name FROM acore_world.updates ORDER BY name'), ['a1.sql', 'b1.sql', 'base_world'])
            self.assertEqual(self.rows('SELECT entry, name FROM acore_world.creature_template ORDER BY entry'), ['1\tWaypoint', '5\tearly'])
            self.assertEqual(self.rows('SELECT id FROM acore_world.later_table ORDER BY id'), ['1', '2'])
        # A new version tries them again; characters never go without their update.
        self.write(self.content / module / 'db-world/base/m1.sql', "INSERT INTO creature_template (entry, name) VALUES (8, 'repaired');")
        self.release(NEW)
        self.write(self.content / module / 'db-characters/c.sql', 'INSERT INTO nowhere VALUES (1);')
        self.guard('begin', 'update', NEW)
        with self.assertRaisesRegex(helper.Failure, 'db-characters/c.sql line 1'):
            self.database()
        self.guard('rollback')
        (self.content / module / 'db-characters/c.sql').unlink()
        self.guard('begin', 'update', NEW)
        done = self.database()
        self.assertEqual([row['file'] for row in done['updatesLeftOut']], [module + 'db-world/base/m2.sql'])
        with self.mysql():
            self.assertEqual(self.rows('SELECT name FROM acore_world.creature_template WHERE entry=8'), ['repaired'])

    def test_what_may_run_twice(self):
        for text in ('', '-- a; comment\nSET @x := 5;', "DELETE FROM `a` WHERE id=1; INSERT INTO `a` VALUES ('x;y', \"it's\");",
                     'DROP TABLE IF EXISTS t; CREATE TABLE t (id int); INSERT INTO t SELECT 1;', 'REPLACE INTO t VALUES (1);',
                     'INSERT INTO t VALUES (1) ON DUPLICATE KEY UPDATE a=1;', "UPDATE `t` SET `a` = 3, b='c - d' WHERE x = y + 1;",
                     'DROP PROCEDURE IF EXISTS p;\nDELIMITER $$\nCREATE PROCEDURE p() BEGIN INSERT INTO z VALUES (1); END $$\nDELIMITER ;\n', 'CREATE TABLE IF NOT EXISTS t (id int);'):
            self.assertTrue(helper.repeatable(text), text)
        for text in ('ALTER TABLE t ADD COLUMN a int;', 'INSERT INTO t VALUES (1);', 'CREATE TABLE t (id int);', 'UPDATE t SET a = a * 2;', 'CALL p();',
                     'DELETE FROM a; INSERT INTO b VALUES (1);', 'UPDATE t JOIN u ON t.a=u.a SET t.b=1;'):
            self.assertFalse(helper.repeatable(text), text)

    def test_a_recipe_corrects_a_servers_sql(self):
        document = json.loads(json.dumps(self.recipe.document))
        document['database'] |= dict(aliases={'dev_world': 'acore_world', 'dev_characters': 'acore_characters'},
                                     skip=['data/sql/updates/db_world/w2_undo.sql'])
        self.recipe = recipes.Recipe(document)
        self.release(OLD, db_world__w1="INSERT INTO creature_template VALUES (7, 'my_dev_world_npc');",
                     db_world__w2="UPDATE dev_world.creature_template SET name='moved' WHERE entry=1;\nUPDATE `dev_characters`.`characters` SET level=1;",
                     db_world__w2_undo="UPDATE dev_world.creature_template SET name='back' WHERE entry=1;")
        self.assertEqual(self.database()['appliedUpdates']['acore_world'], 3)
        with self.mysql():
            self.assertEqual(self.rows('SELECT name FROM acore_world.creature_template ORDER BY entry'), ['moved', 'my_dev_world_npc'])
        self.assertIn('1 files name another database, 1 left out', self.output.getvalue())
        self.assertEqual(list((self.state / 'run').glob('dbimport-*')), [])

    def test_automatic_backups_are_limited_and_the_owners_are_kept(self):
        self.database()
        with self.mysql():
            keep = self.run_helper(helper.backup_database, self.state, None, VERSION, 'manual')['id']
            receipt = db.verify(helper.MYSQL, self.state, VERSION)
            with helper.connected(self.state, None) as (connection, options, _):
                for _ in range(backup.KEEP_AUTOMATIC + 2):
                    newest = backup.create(self.state, connection, options, None, reason='before-update', recipe='azerothcore', revision=OLD,
                                           version=VERSION, uuid=receipt['uuid'])['id']
        names = {path.name for path in (self.state / 'backups').iterdir()}
        self.assertEqual(len(names), backup.KEEP_AUTOMATIC + 1)
        self.assertTrue({keep, newest} <= names)

    def test_the_binary_log_of_an_older_app_version_is_retired_after_a_clean_stop(self):
        original = service.engine_command
        with unittest.mock.patch.object(service, 'retire_binary_log', lambda datadir: False), self.mysql():
            pass  # an older app version: binary logging on
        logs = list((self.state / 'database').glob('binlog.*'))
        self.assertGreaterEqual(len(logs), 2)
        last = max(path for path in logs if path.name != 'binlog.index')
        head = bytearray(last.read_bytes()[:23]); self.assertEqual(head[21] & 1, 0)
        with last.open('r+b') as stream:  # as a killed MySQL leaves it
            stream.seek(21); stream.write(bytes([head[21] | 1]))
        self.assertFalse(service.retire_binary_log(self.state / 'database'))
        self.assertTrue(last.exists())
        with last.open('r+b') as stream:
            stream.seek(21); stream.write(bytes([head[21]]))
        with self.mysql():
            self.assertEqual(self.rows('SELECT @@log_bin'), ['0'])
        self.assertEqual(list((self.state / 'database').glob('binlog.*')), [])
        self.assertIs(service.engine_command, original)


if __name__ == '__main__':
    unittest.main()
