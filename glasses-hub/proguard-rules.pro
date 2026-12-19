# The privileged bridge launches this entry point by name via app_process.
-keep class com.anezium.rokidbus.glasses.audio.GlassesAudioCaptureMain { *; }

# Android has no JNDI. Only Bouncy Castle's optional LDAP certificate store
# and CRL loader refer to these types. KADB uses local X.509 certificates.
-dontwarn javax.naming.NamingEnumeration
-dontwarn javax.naming.NamingException
-dontwarn javax.naming.directory.Attribute
-dontwarn javax.naming.directory.Attributes
-dontwarn javax.naming.directory.DirContext
-dontwarn javax.naming.directory.InitialDirContext
-dontwarn javax.naming.directory.SearchControls
-dontwarn javax.naming.directory.SearchResult
