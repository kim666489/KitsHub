keytool -genkeypair \
  -alias localserver \
  -keyalg RSA \
  -keysize 3072 \
  -validity 365 \
  -storetype PKCS12 \
  -keystore server.p12 \
  -ext "SAN=dns:localhost,ip:127.0.0.1"