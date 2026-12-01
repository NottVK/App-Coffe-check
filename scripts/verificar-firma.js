// Comprueba que el modelo publicado en el servidor lo acepte una app compilada con esta clave pública.
// Uso: node scripts/verificar-firma.js <urlDeLaApi> <clavePublicaBase64>
const { createHash, createPublicKey, verify } = require('node:crypto')

const [api, clave] = process.argv.slice(2)
if (!api || !clave) {
  console.error('Uso: node scripts/verificar-firma.js <urlDeLaApi> <clavePublicaBase64>')
  process.exit(2)
}

const base = api.replace(/\/$/, '')
// Una clave Ed25519 cruda (32 bytes) necesita la cabecera SPKI para que Node la lea
const publica = createPublicKey({
  key: Buffer.concat([Buffer.from('302a300506032b6570032100', 'hex'), Buffer.from(clave, 'base64')]),
  format: 'der',
  type: 'spki',
})
const bytes = async (url) => Buffer.from(await (await fetch(url)).arrayBuffer())

;(async () => {
  const consulta = 'platform=android&appVersion=99.0.0&deviceId=00000000-0000-4000-8000-000000000001'
  const respuesta = await fetch(`${base}/public/v1/models/current?${consulta}`)
  if (respuesta.status === 204) {
    console.log('El servidor no tiene un modelo publicado: no hay firma que comprobar.')
    return
  }
  const manifiesto = await respuesta.json()
  const [modelo, etiquetas, calibracion] = await Promise.all(
    ['model', 'labels', 'calibration'].map((n) => bytes(manifiesto.artifacts[n])),
  )
  // Mismo conjunto que firma la API y verifica ArtifactInstaller.kt
  const huella = createHash('sha256').update(createHash('sha256').update(modelo).digest('hex'))
    .update(etiquetas).update(calibracion).digest()
  const valida = verify(null, huella, publica, Buffer.from(manifiesto.signature, 'base64'))
  console.log(`Modelo ${manifiesto.version}: firma ${valida ? 'VÁLIDA' : 'INVÁLIDA'} con la clave de la app`)
  process.exit(valida ? 0 : 1)
})().catch((error) => {
  console.error('No se pudo comprobar la firma:', error.message)
  process.exit(1)
})
