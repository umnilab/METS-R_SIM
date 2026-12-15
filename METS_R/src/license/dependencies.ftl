METS-R SIM runtime dependencies
Maven coordinates | Declared licenses
<#list dependencyMap as entry>
<#assign p = entry.getKey()>
${p.groupId}:${p.artifactId}:${p.version} | ${entry.getValue()?join(" / ")}
</#list>
