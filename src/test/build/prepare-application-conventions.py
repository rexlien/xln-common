"""Stage isolated shared-convention checks; this helper never invokes Gradle."""
import argparse
import pathlib
import shutil
import textwrap


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('output', type=pathlib.Path, help='New directory for the two isolated projects')
arguments = parser.parse_args()
root = pathlib.Path(__file__).resolve().parents[3]
arguments.output.mkdir(parents=True, exist_ok=False)

settings = """
pluginManagement {
    def versions = new Properties()
    file('buildSrc/common-gradle/toolchain.properties').withInputStream { versions.load(it) }
    plugins {
        id 'org.springframework.boot' version versions.getProperty('springBootVersion')
        id 'com.google.protobuf' version versions.getProperty('protobufPluginVersion')
        id 'org.jetbrains.kotlin.jvm' version versions.getProperty('kotlinVersion')
        id 'io.spring.dependency-management' version versions.getProperty('dependencyManagementPluginVersion')
    }
}
rootProject.name = 'shared-application-convention-check'
"""

build = """
import org.gradle.api.artifacts.result.UnresolvedDependencyResult

buildscript {
    apply from: 'buildSrc/common-gradle/plugin-dependency-management.gradle', to: buildscript
}

plugins {
    id 'java'
    id 'maven-publish'
    id 'com.google.protobuf'
    id 'org.jetbrains.kotlin.jvm'
    id 'io.spring.dependency-management'
    id 'org.springframework.boot' apply false
}
group = 'xln.convention.verification'
version = '1.0'

CONVENTION_APPLY_ORDER

def expected = ['com.fasterxml.jackson.core:jackson-annotations': '2.21',
                'com.fasterxml.jackson.core:jackson-core': '2.21.10',
                'com.fasterxml.jackson.core:jackson-databind': '2.21.10',
                'com.fasterxml.jackson.module:jackson-module-kotlin': '2.21.10',
                'tools.jackson.core:jackson-core': '3.1.10',
                'tools.jackson.core:jackson-databind': '3.1.10',
                'tools.jackson.module:jackson-module-kotlin': '3.1.10',
                'tools.jackson.module:jackson-module-scala_2.13': '3.1.10',
                'at.yawk.lz4:lz4-java': '1.11.4',
                'com.github.luben:zstd-jni': '1.6.0-2',
                'org.xerial.snappy:snappy-java': '1.1.10.10',
                'ch.qos.logback:logback-classic': '1.6.6',
                'ch.qos.logback:logback-core': '1.6.6',
                'net.minidev:json-smart': '2.6.1',
                'net.minidev:accessors-smart': '2.6.1',
                'org.ow2.asm:asm': '9.11.1',
                'org.ow2.asm:asm-analysis': '9.11.1',
                'org.ow2.asm:asm-commons': '9.11.1',
                'org.ow2.asm:asm-tree': '9.11.1',
                'org.ow2.asm:asm-util': '9.11.1',
                'org.apache.httpcomponents:httpclient': '4.5.14',
                'org.apache.httpcomponents:httpmime': '4.5.14',
                'org.apache.httpcomponents:httpcore': '4.4.16',
                'org.apache.kafka:kafka-clients': '4.4.0']
def explicitlyManaged = ['at.yawk.lz4:lz4-java', 'com.github.luben:zstd-jni', 'org.xerial.snappy:snappy-java',
                         'ch.qos.logback:logback-classic', 'ch.qos.logback:logback-core',
                         'net.minidev:json-smart', 'net.minidev:accessors-smart',
                         'org.ow2.asm:asm', 'org.ow2.asm:asm-analysis', 'org.ow2.asm:asm-commons',
                         'org.ow2.asm:asm-tree', 'org.ow2.asm:asm-util',
                         'org.apache.httpcomponents:httpclient', 'org.apache.httpcomponents:httpmime',
                         'org.apache.httpcomponents:httpcore']
dependencies {
    // Versionless declarations exercise management; Kafka also supplies older native transitives.
    expected.keySet().each { module -> implementation module }
}
publishing {
    publications {
        convention(MavenPublication) { from components.java }
    }
}

tasks.register('verifySharedApplicationConvention') {
    group = 'verification'
    dependsOn tasks.named('generateProto'), tasks.named('generatePomFileForConventionPublication')
    doLast {
        def expect = { boolean condition, String message ->
            if (!condition) throw new GradleException(message)
        }
        expect(project.plugins.hasPlugin('org.springframework.boot'), 'Application must apply Boot plugin')
        def pluginResult = project.buildscript.configurations.classpath.incoming.resolutionResult
        expect(pluginResult.allDependencies.findAll { it instanceof UnresolvedDependencyResult }.empty,
                'Actual plugin classpath must resolve')
        def plugins = pluginResult.allComponents.collect { it.moduleVersion }.findAll { it != null }
                .collect { "${it.group}:${it.name}:${it.version}".toString() }
        // The Boot Gradle plugin classpath resolves separately from the application BOM.
        ['tools.jackson.core:jackson-core:3.1.10', 'tools.jackson.core:jackson-databind:3.1.10',
         'com.fasterxml.jackson.core:jackson-annotations:2.21', 'org.apache.commons:commons-lang3:3.20.0'].each { required ->
            expect(plugins.contains(required), "Actual plugin classpath missing ${required}")
        }
        def managed = project.dependencyManagement.managedVersions
        expect(managed['org.springframework.boot:spring-boot'] == '4.1.4', 'Canonical Boot 4.1.4 BOM missing')
        expect(managed['org.springframework.boot:spring-boot-starter-test'] == '4.1.4', 'Boot starter-test must remain 4.1.4')
        expect(managed['jakarta.validation:jakarta.validation-api'] == '3.1.1', 'Retain stable Validation API; no prerelease workaround')
        expected.each { module, version ->
            expect(managed[module] == version, "Managed ${module}: expected ${version}, actual ${managed[module]}")
        }
        def protobuf = project.extensions.getByName('protobuf')
        protobuf.protoc { locator ->
            def version = managed['com.google.protobuf:protobuf-java']
            expect(version != null && locator.artifact == "com.google.protobuf:protoc:${version}",
                    "Generator lookup preceded the final platform: ${locator.artifact}")
        }
        protobuf.plugins { locators ->
            def grpc = managed['io.grpc:grpc-core']
            def grpckt = managed['io.grpc:grpc-kotlin-stub']
            expect(grpc != null && locators.getByName('grpc').artifact == "io.grpc:protoc-gen-grpc-java:${grpc}",
                    'gRPC Java generator must use final platform')
            expect(grpckt != null && locators.getByName('grpckt').artifact == "io.grpc:protoc-gen-grpc-kotlin:${grpckt}:jdk8@jar",
                    'gRPC Kotlin generator must use final platform')
        }
        ['**/ConventionProtocol.java', '**/ConventionProbeGrpc.java', '**/*GrpcKt.kt'].each { pattern ->
            def generated = fileTree(layout.buildDirectory.dir('generated/sources/proto/main')) { include pattern }
            expect(generated.files.size() == 1, "Real generateProto must produce exactly one ${pattern}: ${generated.files}")
        }
        ['compileClasspath', 'runtimeClasspath'].each { scope ->
            def result = project.configurations.getByName(scope).incoming.resolutionResult
            def unresolved = result.allDependencies.findAll { it instanceof UnresolvedDependencyResult }
            expect(unresolved.empty, "${scope}: unresolved dependencies ${unresolved.collect { it.requested.displayName }}")
            def selected = result.allComponents.collect { it.moduleVersion }.findAll { it != null }
                    .collectEntries { [("${it.group}:${it.name}".toString()): it.version] }
            expected.each { module, version ->
                expect(selected[module] == version, "${scope}: expected ${module}:${version}, actual ${selected[module]}")
            }
            selected.each { module, version ->
                if (module.startsWith('com.fasterxml.jackson') && module != 'com.fasterxml.jackson.core:jackson-annotations') {
                    expect(version == '2.21.10', "${scope}: mixed Jackson 2 family ${module}:${version}")
                }
                if (module.startsWith('tools.jackson')) {
                    expect(version == '3.1.10', "${scope}: mixed Jackson 3 family ${module}:${version}")
                }
            }
            logger.lifecycle("Verified ${scope}: Jackson, codecs, Logback, minidev, ASM and Boot-managed Kafka.")
        }

        def pom = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(layout.buildDirectory.file('publications/convention/pom-default.xml').get().asFile)
        def elements = pom.getElementsByTagName('dependency')
        def textOf = { element, name -> element.getElementsByTagName(name).item(0)?.textContent }
        def importedBoms = []
        def exportedManaged = [:]
        for (int i = 0; i < elements.length; i++) {
            def dependency = elements.item(i)
            def module = "${textOf(dependency, 'groupId')}:${textOf(dependency, 'artifactId')}".toString()
            def version = textOf(dependency, 'version')
            if (textOf(dependency, 'scope') == 'import') importedBoms.add("${module}:${version}".toString())
            if (module in explicitlyManaged &&
                    dependency.parentNode.nodeName == 'dependencies' &&
                    dependency.parentNode.parentNode.nodeName == 'dependencyManagement') exportedManaged[module] = version
        }
        // Gradle uses the last import; Maven uses the first. The publishing plugin reverses them.
        expect(importedBoms == ['tools.jackson:jackson-bom:3.1.10', 'com.fasterxml.jackson:jackson-bom:2.21.10',
                                'org.mongodb:mongodb-driver-bom:5.14.0', 'io.netty:netty-bom:4.2.22.Final',
                                'org.springframework.boot:spring-boot-dependencies:4.1.4'],
                "Published BOM imports must give security precedence under Maven first-import semantics: ${importedBoms}")
        explicitlyManaged.each { module ->
            expect(exportedManaged[module] == expected[module], "Published shared security management missing: ${module}")
        }
        logger.lifecycle('Verified application convention order, final generators and generated Maven dependency management; no production compilation or application startup.')
    }
}
"""

for name, order in [('common-first', ['common', 'boot']), ('boot-first', ['boot', 'common'])]:
    project = arguments.output / name
    for relative in [
        'common-gradle/common.gradle',
        'common-gradle/boot.gradle',
        'common-gradle/dependency-management.gradle',
        'common-gradle/plugin-dependency-management.gradle',
        'common-gradle/toolchain.properties',
        'src/main/groovy/xln/gradle/Dependency.groovy',
    ]:
        destination = project / 'buildSrc' / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(root / 'buildSrc' / relative, destination)
    (project / 'settings.gradle').write_text(textwrap.dedent(settings).lstrip())
    apply_order = '\n'.join(f"apply from: 'buildSrc/common-gradle/{convention}.gradle'" for convention in order)
    (project / 'build.gradle').write_text(textwrap.dedent(build).lstrip().replace('CONVENTION_APPLY_ORDER', apply_order))
    proto = project / 'src/main/proto/convention.proto'
    proto.parent.mkdir(parents=True)
    proto.write_text(textwrap.dedent('''\
        syntax = "proto3";
        package xln.convention;
        option java_package = "xln.convention";
        option java_outer_classname = "ConventionProtocol";
        message ProbeMessage { string value = 1; }
        service ConventionProbe { rpc echo(ProbeMessage) returns (ProbeMessage); }
        '''))
    print(f'Staged {name}: {project.resolve()}', flush=True)
