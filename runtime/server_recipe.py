#!/usr/bin/env python3
"""Server recipes: what the guest helper needs to know about one AzerothCore server.

A recipe (config/server-recipes/*.json, or one the owner imported) names the server's source, where
its programs and content come from, its client's update-field layout, which data it reads, the
collation its database expects and the settings the app writes over its configuration templates.
Everything else is AzerothCore's own: the same three programs, the same dbimport, the same data
formats. The app passes the active profile's recipe together with the exact server revision the
profile runs (its selection document, `run --recipe`); both are checked here again, because an
imported recipe is only data.

Values are written exactly as they stand after `key = `. Four placeholders are expanded:
{content} (the server's content folder), {data} (the world data), {state} (the private state
folder) and {db:<name>} (the quoted connection string of one of the profile's databases).

A server is built on the device from the recipe's source, the modules it adds (each its own
repository at an exact commit), its CMake options and its patches (runtime/source_kit.py).
"""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re

if __package__:
    from . import mysql_bootstrap as db
else:
    import mysql_bootstrap as db

SCOPE = 'azerrothmulti-server-recipe'
SELECTION_SCOPE = 'azerrothmulti-server-selection'
FORMAT = 1
MAX_BYTES = 256 << 10
CLIENT_BUILD = 12340
ENGINES = ('azerothcore', 'stock')
PROGRAMS_FROM = ('bundle', 'build')
CONTENT_FROM = ('bundle', 'source')
CLIENT_KINDS = ('own', 'windows')
DBC_SOURCES = ('snapshot', 'client', 'folder', 'official-v20')
TERRAIN_SOURCES = ('client', 'folder', 'stock-profile', 'official-v20')
COLLATIONS = ('utf8mb4_general_ci', 'utf8mb4_unicode_ci', 'utf8mb4_0900_ai_ci')
ID = re.compile(r'[a-z0-9][a-z0-9.-]{1,39}')
REVISION = re.compile(r'[0-9a-f]{40}')
REPOSITORY = re.compile(r'[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}')
CONFIGURATION_FILE = re.compile(r'(authserver|worldserver)\.conf|modules/[A-Za-z0-9_.-]{1,96}\.conf')
KEY = re.compile(r'[A-Za-z0-9_][A-Za-z0-9_.\-]{0,127}')
ENVIRONMENT = re.compile(r'AC_[A-Z0-9_]{1,120}')
INCLUDE = re.compile(r'(?:[A-Za-z0-9_.\-]+|\*)(?:/(?:[A-Za-z0-9_.\-]+|\*)){0,7}')
SCHEMA = re.compile(r'[A-Za-z0-9_]{1,64}')
SQL_FILE = re.compile(r'(?:data/sql|modules/[A-Za-z0-9_.\-]+)(?:/[A-Za-z0-9_.\-]+){1,8}\.sql')
PLACEHOLDER = re.compile(r'\{([a-z]+)(?::([a-z_0-9]+))?\}')
# A placed file or folder: where it stands in the source ('*' for any characters of one name) and where the content has it.
PLACE_FROM = re.compile(r'[A-Za-z0-9_.\-*]+(?:/[A-Za-z0-9_.\-*]+){0,11}')
PLACE_TO = re.compile(r'[A-Za-z0-9_.\-]+(?:/[A-Za-z0-9_.\-]+){0,11}')
MODULE = re.compile(r'[A-Za-z0-9_][A-Za-z0-9_.\-]{0,63}')
OPTION = re.compile(r'-D([A-Za-z_][A-Za-z0-9_]{0,63})=(.{0,400})')
PATCH = re.compile(r'[A-Za-z0-9][A-Za-z0-9_.\-]{0,90}\.patch')
FOLDER = re.compile(r'\.|[A-Za-z0-9_.\-]+(?:/[A-Za-z0-9_.\-]+){0,11}')
# What the build steps themselves decide (azm-build): where things go, the worker gate, and that nothing is fetched.
OWN_OPTIONS = frozenset(('CMAKE_BUILD_TYPE', 'CMAKE_INSTALL_PREFIX', 'CMAKE_C_COMPILER', 'CMAKE_CXX_COMPILER', 'CMAKE_TOOLCHAIN_FILE',
                         'CMAKE_C_COMPILER_LAUNCHER', 'CMAKE_CXX_COMPILER_LAUNCHER', 'CMAKE_C_LINKER_LAUNCHER', 'CMAKE_CXX_LINKER_LAUNCHER',
                         'GIT_EXECUTABLE', 'CONF_DIR', 'BUILD_TESTING'))
MAX_SETTINGS, MAX_VALUE, MAX_MODULES, MAX_PATCHES, MAX_PATCH_BYTES = 512, 1024, 64, 64, 128 << 10
FIELDS = {'formatVersion', 'scope', 'id', 'label', 'summary', 'engine', 'source', 'programs', 'content', 'compatibility',
          'clients', 'world', 'database', 'configuration', 'notes', 'build'}


class Invalid(ValueError):
    pass


def require(condition, reason):
    if not condition:
        raise Invalid('server recipe: ' + reason)


def _object(value, fields, name, optional=()):
    require(type(value) is dict and set(value) <= set(fields) | set(optional) and set(fields) <= set(value),
            f'{name} must hold {", ".join(sorted(fields))}')
    return value


def _text(value, name, maximum, empty=False):
    require(type(value) is str and len(value) <= maximum and (empty or value.strip()) and value.isprintable(), f'invalid {name}')
    return value


def _choices(value, allowed, name):
    require(type(value) is list and value and len(set(map(str, value))) == len(value) and all(item in allowed for item in value),
            f'{name} must list some of {", ".join(allowed)}')
    return tuple(value)


def _below(name):
    return '..' not in name.split('/')


def _whole(value, low, high, name):
    require(type(value) is int and low <= value <= high, f'invalid {name}')
    return value


class Recipe:
    """One validated recipe document."""

    def __init__(self, document: dict):
        require(type(document) is dict and set(document) <= FIELDS and FIELDS - {'notes', 'build'} <= set(document), 'unknown or missing fields')
        require(document['formatVersion'] == FORMAT and document['scope'] == SCOPE, 'this is not a server recipe this version reads')
        require(type(document['id']) is str and ID.fullmatch(document['id']), 'invalid id')
        self.document, self.id = document, document['id']
        self.label = _text(document['label'], 'label', 40)
        self.summary = _text(document['summary'], 'summary', 240, empty=True)
        self.engine = document['engine']
        require(self.engine in ENGINES, 'unknown engine')
        source = _object(document['source'], ('repository', 'commit'), 'source', ('modules',))
        self.repository, self.commit = source['repository'], source['commit']
        require(type(self.repository) is str and (not self.repository or REPOSITORY.fullmatch(self.repository)), 'invalid repository')
        require(type(self.commit) is str and (not self.commit or REVISION.fullmatch(self.commit)), 'a commit is its 40 hexadecimal digits')
        self.modules = self._modules(source.get('modules', []))
        self.options, self.patches = self._build(document.get('build', {}))
        programs = _object(document['programs'], ('from',), 'programs', ('kit',))
        self.programs_from, self.kit = programs['from'], programs.get('kit', '')
        require(self.programs_from in PROGRAMS_FROM, 'programs come from the bundle or a build')
        require(type(self.kit) is str and (not self.kit or ID.fullmatch(self.kit)), 'invalid kit name')
        content = _object(document['content'], ('from',), 'content', ('include', 'place'))
        self.content_from = content['from']
        require(self.content_from in CONTENT_FROM, 'content comes from the bundle or the source')
        include = content.get('include', [])
        require(type(include) is list and len(include) <= 64 and
                all(type(item) is str and INCLUDE.fullmatch(item) and '..' not in item.split('/') for item in include), 'invalid content paths')
        require(self.content_from != 'source' or include, 'content from the source names its folders')
        self.include = tuple(include)
        place = content.get('place', {})
        require(type(place) is dict and len(place) <= 32 and
                all(type(source) is str and PLACE_FROM.fullmatch(source) and _below(source) and PLACE_TO.fullmatch(target) and _below(target)
                    for target, source in place.items()), 'invalid placed content')
        self.place = dict(place)
        compatibility = _object(document['compatibility'], ('clientBuild', 'questLogSlots', 'containerSlots'), 'compatibility')
        require(compatibility['clientBuild'] == CLIENT_BUILD, 'only client build 12340 is supported')
        self.quest_log_slots = _whole(compatibility['questLogSlots'], 1, 2048, 'questLogSlots')
        self.container_slots = _whole(compatibility['containerSlots'], 1, 512, 'containerSlots')
        clients = _object(document['clients'], ('kinds', 'default'), 'clients')
        self.client_kinds = _choices(clients['kinds'], CLIENT_KINDS, 'client kinds')
        self.default_client = clients['default']
        require(self.default_client in self.client_kinds, 'the default client is one of its kinds')
        world = _object(document['world'], ('dbc', 'terrain'), 'world')
        self.dbc_sources = _choices(world['dbc'], DBC_SOURCES, 'DBC sources')
        self.terrain_sources = _choices(world['terrain'], TERRAIN_SOURCES, 'terrain sources')
        database = _object(document['database'], ('collation',), 'database', ('aliases', 'skip'))
        self.collation = database['collation']
        require(self.collation in COLLATIONS, 'unknown database collation')
        # A server's SQL sometimes names its author's own database, or ships a file its updater should not run.
        aliases, skip = database.get('aliases', {}), database.get('skip', [])
        require(type(aliases) is dict and len(aliases) <= 32 and all(SCHEMA.fullmatch(name) and name not in db.DATABASES and target in db.DATABASES
                                                                     for name, target in aliases.items()), 'invalid database aliases')
        require(type(skip) is list and len(skip) <= 256 and all(type(name) is str and SQL_FILE.fullmatch(name) and '..' not in name.split('/')
                                                                for name in skip), 'invalid skipped SQL files')
        self.aliases, self.skip = dict(aliases), frozenset(skip)
        self.settings, self.environment = self._configuration(document['configuration'])
        notes = document.get('notes', [])
        require(type(notes) is list and len(notes) <= 32, 'invalid notes')
        for note in notes:
            _text(note, 'note', 1000)
        self.notes = tuple(notes)

    @staticmethod
    def _modules(value):
        """Modules the server's own repository does not hold, each a repository at an exact commit."""
        require(type(value) is list and len(value) <= MAX_MODULES, 'invalid modules')
        rows = []
        for row in value:
            row = _object(row, ('name', 'repository', 'commit'), 'module')
            require(all(type(item) is str for item in row.values()) and MODULE.fullmatch(row['name']) and row['name'].strip('.')
                    and REPOSITORY.fullmatch(row['repository']) and REVISION.fullmatch(row['commit']),
                    'a module has a name, a repository and an exact commit')
            rows.append((row['name'], row['repository'], row['commit']))
        require(len({name.lower() for name, _repository, _commit in rows}) == len(rows), 'a module is named twice')
        return tuple(rows)

    @staticmethod
    def _build(value):
        """CMake options beyond the build steps' own (None: this recipe says nothing), and patches for the source."""
        value = _object(value, (), 'build', ('options', 'patches'))
        options, patches = value.get('options'), value.get('patches', [])
        if options is not None:
            require(type(options) is list and len(options) <= 64 and all(type(item) is str and item.isprintable() for item in options), 'invalid build options')
            names = []
            for item in options:
                found = OPTION.fullmatch(item)
                require(found and found[1] not in OWN_OPTIONS and not found[1].startswith('FETCHCONTENT_'), f'build option not allowed: {item[:80]}')
                names.append(found[1])
            require(len(set(names)) == len(names), 'a build option is set twice')
            options = tuple(options)
        require(type(patches) is list and len(patches) <= MAX_PATCHES, 'invalid patches')
        rows = []
        for row in patches:
            row = _object(row, ('name', 'directory', 'text'), 'patch')
            require(all(type(item) is str for item in row.values()) and PATCH.fullmatch(row['name']) and FOLDER.fullmatch(row['directory'])
                    and _below(row['directory']) and row['text'].endswith('\n') and
                    all(char in '\n\t\r' or char.isprintable() for char in row['text']), 'a patch has a name, a directory and its text')
            rows.append((row['name'], row['directory'], row['text']))
        require(len({name for name, _directory, _text in rows}) == len(rows), 'a patch is named twice')
        require(sum(len(text.encode()) for _name, _directory, text in rows) <= MAX_PATCH_BYTES, 'the patches are too large')
        return options, tuple(rows)

    def revision(self, commit: str) -> str:
        """What identifies this server's version: its commit, or with modules a hash over that and theirs."""
        require(type(commit) is str and REVISION.fullmatch(commit), 'the server\'s commit is unknown')
        if not self.modules:
            return commit
        text = 'azerrothmulti-server-revision-v1\n' + commit + '\n' + ''.join(
            f'{name}\t{repository.lower()}\t{at}\n' for name, repository, at in sorted(self.modules))
        return hashlib.sha256(text.encode()).hexdigest()[:40]

    @staticmethod
    def _configuration(value):
        require(type(value) is dict and len(value) <= 128, 'configuration maps files to settings')
        settings, environment, count = {}, {}, 0
        for name, rows in value.items():
            require(type(rows) is dict and (name == 'environment' or CONFIGURATION_FILE.fullmatch(name)),
                    f'configuration names no such file: {str(name)[:80]}')
            for key, text in rows.items():
                count += 1
                require(count <= MAX_SETTINGS and type(key) is str and type(text) is str and len(text) <= MAX_VALUE and
                        (ENVIRONMENT if name == 'environment' else KEY).fullmatch(key) and text.isprintable(), f'invalid setting {str(key)[:80]}')
                for found in PLACEHOLDER.finditer(text):
                    kind, argument = found.groups()
                    require((kind in ('content', 'data', 'state') and argument is None) or
                            (kind == 'db' and argument in db.DATABASES), f'unknown placeholder {found[0]}')
            if name == 'environment':
                environment = dict(rows)
            else:
                settings[name] = dict(rows)
        return settings, environment

    @classmethod
    def load(cls, path: Path) -> 'Recipe':
        with Path(path).open('rb') as stream:
            raw = stream.read(MAX_BYTES + 1)
        require(len(raw) <= MAX_BYTES, 'the file is too large')
        try:
            return cls(json.loads(raw))
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise Invalid('server recipe: the file is not JSON') from error

    def expand(self, text: str, *, content: Path, data: Path, state: Path, database_info) -> str:
        values = {'content': str(content), 'data': str(data), 'state': str(state)}
        return PLACEHOLDER.sub(lambda found: database_info(found[2]) if found[1] == 'db' else values[found[1]], text)


class Selection:
    """The active profile's recipe and the exact server revision its programs and content are."""

    def __init__(self, recipe: Recipe, revision: str):
        require(REVISION.fullmatch(revision or ''), 'the selection names no server revision')
        self.recipe, self.revision = recipe, revision

    @classmethod
    def load(cls, path: Path) -> 'Selection':
        with Path(path).open('rb') as stream:
            raw = stream.read(MAX_BYTES + 1)
        require(len(raw) <= MAX_BYTES, 'the selection is too large')
        document = json.loads(raw)
        _object(document, ('formatVersion', 'scope', 'serverRevision', 'recipe'), 'selection')
        require(document['formatVersion'] == FORMAT and document['scope'] == SELECTION_SCOPE, 'unknown selection document')
        return cls(Recipe(document['recipe']), document['serverRevision'])


def repository_recipe(name: str) -> Recipe:
    """A recipe this repository ships, for tests and CI."""
    return Recipe.load(Path(__file__).resolve().parents[1] / 'config/server-recipes' / f'{name}.json')
