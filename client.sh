keytool -exportcert \
  -alias localserver \
  -keystore server.p12 \
  -storetype PKCS12 \
  -file server.crt

keytool -importcert \
  -alias localserver \
  -file server.crt \
  -keystore client-trust.p12 \
  -storetype PKCS12