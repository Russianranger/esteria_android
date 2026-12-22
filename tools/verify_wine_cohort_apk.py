#!/usr/bin/env python3
"""Check one APK against all exact public-cohort assets and selected source locks."""
import argparse
import hashlib
import json
from pathlib import Path
import zipfile

try:
    from . import fetch_wine_cohort as consumer
except ImportError:
    import fetch_wine_cohort as consumer

release=consumer.release
require=release.require


def apk_assets(apk,assets,inputs):
    """Validate complete selected APK subtrees; other product providers are separate."""
    expected={'assets/'+name:pin for name,pin in assets.items()}
    expected.update(inputs)
    prefixes={'assets/'+name+'/' for name in release.PROVIDERS}
    with release.client.archives.plain_file(apk) as raw,release.client.checked_zip(raw,expected,
            maximum_bytes=2<<30,maximum_entries=8192) as archive:
        names=set(archive.namelist())
        require({name for name in names if any(name.startswith(prefix) for prefix in prefixes)}==
            {name for name in expected if any(name.startswith(prefix) for prefix in prefixes)},'cohort-apk-provider-subtree-set')
        for name,pin in expected.items():
            item=archive.getinfo(name)
            require(item.file_size==pin['bytes'] and not item.is_dir(),'cohort-apk-member-size:'+name)
            if name.endswith('.archive'):require(item.compress_type==zipfile.ZIP_STORED,'cohort-apk-archive-must-be-stored:'+name)
            with archive.open(item) as incoming:
                require(release.client.archives.hash_stream(incoming,item.file_size)==pin['sha256'],'cohort-apk-member-hash:'+name)
    return dict(assets=len(expected),providerSubtrees=len(prefixes),allExpectedAssetBytesVerified=True)


def verify(apk,directory,lock_path,source,renderer_provider=None):
    lock,source=consumer.selection(lock_path,source)
    expected=consumer.expected_assets(lock)
    for name,pin in expected.items():release.client.verify_identity(directory/name,pin)
    require(consumer.recipe_verify(source,lock_path,directory)==expected,'cohort-apk-complete-source-and-provider-receipt')
    assets=json.loads(release.client.small(directory/'provider-assets-receipt.json'))
    x11=lock['recipeInputs'].get('runtime/wine-arm64-adoption/x11-runtime.lock.json')
    require(x11 is not None,'cohort-apk-selected-x11-closure-not-retained')
    inputs={'assets/sources.lock.json':lock['selectedInputs']['sources.lock.json'],
        'assets/runtime-sources.lock.json':lock['selectedInputs']['runtime/runtime-sources.lock.json'],
        'assets/x11-runtime.lock.json':x11}
    members = assets['members']
    renderer = {}
    if renderer_provider is not None:
        from tools import stock_renderer_provider
        contract = release.ROOT / 'runtime/client/renderer-compatibility.json'
        members = stock_renderer_provider.apk_members(members, contract, renderer_provider)
        renderer = dict(rendererSelection=json.loads(release.client.small(contract)),
                        rendererContract=release.identity(contract))
    result=apk_assets(apk,members,inputs)
    return dict(formatVersion=1,scope='coherent-source-owned-wine-cohort-apk-bytes-only',apk=release.identity(apk),
        releaseSelection=release.identity(lock_path),cohortTag=lock['tag'],cohortRecipe=lock['targetCommit'],
        runtimeArchiveSha256=release.measured.RUNTIME,selectedInputs=lock['selectedInputs'],**result,**renderer,
        allProviderAndCorrespondingSourceBytesReadBack=True,publicPublicationVerifiedHere=False,
        completeWineSourceReadBackHere=False,persistentSigningQualified=False,androidExecutionQualified=False,
        hardwareQualified=False,commonMainQualified=False,assetsQualified=False,gameplayQualified=False)


def server_profile_paths(args):
    """Require an explicit, complete profile before opening large inputs.

    The historical stock profile keeps its original default and verifier. The
    local-game profile replaces both programs and extractors together; neither
    optional provider is inferred from a directory or a caller's qualification
    flag.
    """
    profile=getattr(args,'server_profile','stock')
    programs=getattr(args,'playerbots_programs_provider',None)
    data=getattr(args,'data_tools_provider',None)
    require(profile in ('stock','local-game'),'coherent-apk-unknown-server-profile')
    if profile=='stock':
        require(programs is None and data is None,'coherent-apk-stock-profile-rejects-optional-providers')
        return profile,[args.server_providers/name for name in ('programs','extractors','content')]
    require(programs is not None and data is not None,'coherent-apk-local-game-profile-requires-both-providers')
    return profile,[programs,data,args.server_providers/'content']


def server_profile_checks(args,profile):
    from tools import qualify_server_providers as stock
    if profile=='stock':return stock.verify_final(args.server_providers,args.dependency_provider,args.apk)
    from tools import provider_playerbots_programs as programs,provider_server_data_tools as data
    # Each factory performs its own complete corresponding-source and paired
    # debug verification. The helper profile also rechecks the original stock
    # factory, rather than accepting a producer's boolean source claim.
    checks=dict(programs=programs.verify(args.playerbots_programs_provider,apk=args.apk),
        dataTools=data.verify(args.data_tools_provider,apk=args.apk),
        content=stock.content.verify(args.server_providers/'content',apk=args.apk),
        dependencies=stock.dependencies.verify(args.dependency_provider,apk=args.apk))
    return dict(formatVersion=1,scope='four-server-component-local-game-install-profile-apk-byte-verification',
        apk=stock.files.identity(args.apk),providers=checks,sourceCompanionAndPairedDebugVerified=True,
        stockContentAndDatabaseRuntimeArchivesUnchanged=True,playerbotsSchemaHelperIncluded=True,
        composedDataToolsIncluded=True,androidGuestExecuted=False,serverProgramsExecuted=False,
        sqlExecuted=False,localWorldReadinessQualified=False,androidRuntimeQualified=False,
        playerbotsAiQualified=False,gameplayQualified=False)


def complete(args):
    from tools import verify_android_proot as proot
    from tools import package_combined_android as combined
    profile,server_directories=server_profile_paths(args)
    renderer_provider = getattr(args, 'stock_renderer_provider', None)
    require(renderer_provider is None or profile == 'local-game', 'stock-renderer-requires-local-game-profile')
    proof=verify(args.apk,args.cohort_release,args.release_lock,args.packaging_source,renderer_provider)
    proof['proot']=proot.verify(args.proot_provider,args.apk)
    proof['prootCorrespondingSources']=combined.proot_sources(args.proot_sources,args.proot_provider)
    proof['serverProviders']=server_profile_checks(args,profile)
    notices=combined.ndk_notices(args.ndk_archive)
    directories=[args.proot_provider,args.dependency_provider,*server_directories]
    assets=json.loads(release.client.small(args.cohort_release/'provider-assets-receipt.json'))
    expected={'assets/'+name for name in assets['members']}
    if renderer_provider is not None:
        expected.add('assets/client-runtime/renderer-compatibility.json')
    for directory in directories:
        for path in (directory/'assets').rglob('*'):
            if path.is_file():expected.add('assets/'+str(path.relative_to(directory/'assets')))
    expected.update({'assets/'+directory+'/'+name for directory,names in combined.HELPER_SETS.items()
        for name in (*names,'manifest.json')})
    esteria=getattr(args,'esteria_bundle',None)
    if esteria is not None:
        # The optional Esteria profile: its descriptor, its lock and the three archives, stored as the descriptor pins.
        descriptor=json.loads(release.client.small(esteria/'profile-bundle.json'))
        expected.update({'assets/profiles/esteria-custom/'+name for name in ('profile-bundle.json','sources.lock.json',
            'server-programs.archive','server-content.archive','server-extractors.archive')})
        proof['esteriaProfile']=dict(serverRevision=descriptor['serverRevision'],clientRevision=descriptor['clientRevision'],
            descriptor=release.client.identity(esteria/'profile-bundle.json'))
    client_bundle=getattr(args,'esteria_client_bundle',None)
    client_members={}
    if client_bundle is not None:
        # The Esteria client and its shader translator, stored as the bundle descriptor pins (its input lock stays out).
        described=json.loads(release.client.small(client_bundle/'client-bundle.json'))
        client_members={'assets/profiles/esteria-custom/client-bundle.json':release.client.identity(client_bundle/'client-bundle.json')}
        client_members.update({'assets/profiles/esteria-custom/'+name:pin for name,pin in described['files'].items()
            if name!='shader-tools/input-lock.json'})
        expected.update(client_members)
        proof['esteriaClient']=dict(clientRevision=described['clientRevision'],shaderTools=described['shaderTools'],
            descriptor=client_members['assets/profiles/esteria-custom/client-bundle.json'])
    standard_client=getattr(args,'standard_client_bundle',None)
    if standard_client is not None:
        # This app's client in the ordinary 3.3.5a layout; its shader translator is the Esteria bundle's.
        described=json.loads(release.client.small(standard_client/'client-bundle.json'))
        members={'assets/profiles/standard-client/client-bundle.json':release.client.identity(standard_client/'client-bundle.json')}
        members.update({'assets/profiles/standard-client/'+name:pin for name,pin in described['files'].items()})
        client_members.update(members)
        expected.update(members)
        proof['standardClient']=dict(clientRevision=described['clientRevision'],protocol=described['protocol'],
            shaderTools=described['shaderTools'],descriptor=members['assets/profiles/standard-client/client-bundle.json'])
    windows_layers=getattr(args,'windows_client_layers',None)
    if windows_layers is not None:
        # The Direct3D 9 layer for servers' own Windows clients, with its licence.
        described=json.loads(release.client.small(windows_layers/'layers.json'))
        members={'assets/windows-client-layers/layers.json':release.client.identity(windows_layers/'layers.json')}
        members.update({'assets/windows-client-layers/'+name:pin for name,pin in described['files'].items()})
        client_members.update(members)
        expected.update(members)
        proof['windowsClientLayers']=dict(name=described['name'],version=described['version'],files=described['files'])
    # The server recipes, byte for byte from the repository.
    recipes={'assets/server-recipes/'+path.name:release.client.identity(path)
        for path in sorted((release.ROOT/'config/server-recipes').glob('*.json'))}
    client_members.update(recipes)
    expected.update(recipes)
    controller_addons=getattr(args,'esteria_controller_addons',None)
    if controller_addons is not None:
        # The Esteria controller AddOns (ConsolePortLK and the setup AddOn): the descriptor and its archive, stored as pinned.
        described=json.loads(release.client.small(controller_addons/'controller-addons.json'))
        require(described['scope']=='esteria-controller-addons' and described['archive']['file']=='controller-addons.tar.gz',
            'coherent-apk-esteria-controller-addons-descriptor')
        addon_members={'assets/profiles/esteria-custom/controller-addons.json':release.client.identity(controller_addons/'controller-addons.json'),
            'assets/profiles/esteria-custom/controller-addons.archive':dict(bytes=described['archive']['bytes'],sha256=described['archive']['sha256'])}
        client_members.update(addon_members)
        expected.update(addon_members)
        proof['esteriaControllerAddOns']=dict(label=described['label'],consolePort=described['consolePort'],
            folders=described['folders'],descriptor=addon_members['assets/profiles/esteria-custom/controller-addons.json'])
    # AzeRRothMulti build kits: the guest build scripts and pinned kit manifests, byte for byte from the repository.
    build_kit=release.ROOT/'app/src/main/assets/build-kit'
    build_kit_members={'assets/build-kit/'+path.relative_to(build_kit).as_posix():path
        for path in sorted(build_kit.rglob('*')) if path.is_file()} if build_kit.is_dir() else {}
    expected.update(build_kit_members)
    expected.update({'assets/'+name for name in ('sources.lock.json','runtime-sources.lock.json','x11-runtime.lock.json',
        'runtime.properties','notices/ESTERIA-GPL-3.0.txt','notices/FTA-MIT-LICENSE.txt',
        'notices/LLVM-RUNTIME-NOTICE.txt','notices/NDK-28.2.13676358-NOTICE.txt','notices/NDK-SYSROOT-NOTICE.txt')})
    with release.client.archives.plain_file(args.apk) as incoming,zipfile.ZipFile(incoming) as archive:
        names=archive.namelist();require(len(names)==len(set(names)),'coherent-apk-duplicate')
        require({n for n in names if n.startswith('assets/') and not n.endswith('/')}==expected,'coherent-apk-complete-asset-set')
        require({n for n in names if n.startswith('lib/') and not n.endswith('/')}==combined.NATIVE_FILES,'coherent-apk-native-ABI-set')
        for name,pin in client_members.items():
            entry=archive.getinfo(name)
            require(entry.file_size==pin['bytes'] and hashlib.sha256(archive.read(name)).hexdigest()==pin['sha256'] and
                    (not name.endswith('.archive') or entry.compress_type==zipfile.ZIP_STORED),'coherent-apk-esteria-client-member:'+name)
        combined.verify_helpers(archive);combined.verify_ndk_notices(archive,notices)
        for name in ('sources.lock.json','runtime-sources.lock.json','x11-runtime.lock.json'):
            source=release.ROOT/('sources.lock.json' if name=='sources.lock.json' else
                'runtime/runtime-sources.lock.json' if name=='runtime-sources.lock.json' else 'runtime/bridges/x11-runtime.lock.json')
            require(archive.read('assets/'+name)==release.client.small(source),'coherent-apk-current-source-profile')
        require(archive.read('assets/runtime.properties')==release.client.small(release.ROOT/'app/src/main/assets/runtime.properties'),
            'coherent-apk-current-runtime-properties')
        for name,path in build_kit_members.items():
            require(archive.read(name)==path.read_bytes(),'coherent-apk-build-kit-asset:'+name)
    proof.update(scope='source-and-paired-debug-verified-stock-and-selected-wine-coherent-apk-bytes' if profile=='stock' else
            'source-and-paired-debug-verified-local-game-profile-apk-bytes',
        completeAssetInventoryVerified=True,exactCurrentHelperClosureVerified=True,ndkNotices=notices,
        stockServerProgramsContentAndExtractorsIncluded=profile=='stock',composedDataToolsIncluded=profile=='local-game',
        debugAndSourceCompanionsKeptOutsideApk=True,serverProgramsExecuted=False,sqlExecuted=False)
    if profile=='local-game':
        proof.update(serverProfile=profile,playerbotsSchemaHelperIncluded=True,stockExtractorsIncluded=False,
            localGameRuntimeExecutionQualified=False,localWorldReadinessQualified=False,playerbotsAiQualified=False,
            gameLoginQualified=False,deviceTestCandidate=False)
    return proof


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ('apk','cohort-release','release-lock','packaging-source','output'):parser.add_argument('--'+name,type=Path,required=True)
    for name in ('proot-provider','proot-sources','ndk-archive','server-providers','dependency-provider'):
        parser.add_argument('--'+name,type=Path,required=True)
    parser.add_argument('--server-profile',choices=('stock','local-game'),default='stock')
    parser.add_argument('--playerbots-programs-provider',type=Path)
    parser.add_argument('--data-tools-provider',type=Path)
    parser.add_argument('--stock-renderer-provider',type=Path)
    parser.add_argument('--esteria-bundle',type=Path,help='Esteria profile bundle directory packaged with -PesteriaProfileBundleDir')
    parser.add_argument('--esteria-client-bundle',type=Path,help='Esteria client bundle directory packaged with -PesteriaClientBundleDir')
    parser.add_argument('--standard-client-bundle',type=Path,help='standard client bundle directory packaged with -PstandardClientBundleDir')
    parser.add_argument('--windows-client-layers',type=Path,help='Direct3D layer directory packaged with -PwindowsClientLayersDir')
    parser.add_argument('--esteria-controller-addons',type=Path,help='Esteria controller AddOn bundle packaged with -PesteriaControllerAddOnsDir')
    args=parser.parse_args();require(not args.output.exists(),'cohort-apk-evidence-output-exists')
    result=complete(args)
    release.wine.write_new(args.output,release.encoded(result));print(json.dumps(result,indent=2))


if __name__=='__main__':main()
