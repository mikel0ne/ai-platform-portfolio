# Comparativa de rerankers para el RAG de AutoOps

Medida entre el 25 y el 28 de diciembre de 2026. Responde a tres preguntas: si un reranker mejora la búsqueda híbrida de AutoOps,
cuál, y a qué coste.

**En corto: sí, y con claridad.** Horizon small, un modelo pequeño que corre en CPU y sin cuota, pone la sección correcta la primera en 134 de
238 preguntas en vez de 99, y entre las cinco que lee el modelo en 195 en vez de 177 (p < 0,001 en los dos casos). La mejora llega a la
respuesta: en las 24 preguntas donde decide si el modelo ve la sección correcta, las respuestas correctas pasan de 18 a las 24. Y empata en calidad con
BGE v2 m3, mucho mayor, siendo unas seis veces más rápido.

## Decisión

- **Horizon small** (`Horizon-Labs/multilingual-reranker-small`), desplegado en el clúster, lee **10 candidatos** y su
  orden decide.
- **Gemini** (`gemini-3.1-flash-lite`) de respaldo si Horizon no responde a tiempo. Si fallan los dos, se mantiene el orden
  de la búsqueda.
- Se retiran el reranker inglés que había en el clúster (`ms-marco-MiniLM-L-6-v2`) y el alojado en Cloudflare
  (`bge-reranker-base`).

Gemini acierta más que Horizon, pero gasta una petición por búsqueda de una cuota compartida. Ordenar pasajes es una tarea
muy específica para la que hay modelos pequeños: se prefiere uno propio, sin cuota, y Gemini queda para cuando falle.

## Cómo se llegó hasta aquí

- **El primero.** La primera versión activó el módulo de reranking de Weaviate con su modelo habitual, `ms-marco-MiniLM-L-6-v2`. Era una elección razonable:
  viene integrado con la base de datos, corre en CPU y reordenar es lo que se recomienda para mejorar un RAG. Las respuestas parecían buenas.
- **El hallazgo.** Después se evaluó cada etapa por separado, no solo el conjunto: qué encuentra la búsqueda, qué hace con ello el reranker, qué da por bueno el
  calificador de fragmentos y qué dice la respuesta. Ahí se vio: en las 33 preguntas difíciles la búsqueda sola ponía la sección correcta la primera en 23, y con el reranker en 16.
  El modelo se entrenó en inglés y los documentos están en español. El bucle correctivo lo compensaba, y por eso el conjunto parecía sano.
- **La búsqueda de otro.** Se apagó. Lo sustituyó `bge-reranker-base`, alojado en Cloudflare y con solo un voto, que apenas aportaba (gana 6, pierde 4). Entonces se compararon
  las opciones de este documento con los mismos candidatos.
- **El resultado.** Horizon small, entrenado también en español, ordena como un modelo mucho mayor, en la sexta parte de tiempo y sin cuota.

## Comprobación del diseño desplegado

Sobre las 238 preguntas sintéticas publicadas, con otro modelo de embeddings (`gemini-embedding-001`, no el de la
aplicación), así que las cifras no son comparables con las de más abajo:

| Diseño | 1.ª | Entre las 5 |
|---|---|---|
| Búsqueda sin reranker | 109 | 190 |
| Horizon vota | 120 | 196 |
| **Horizon decide (desplegado)** | **132** | **193** |

Mejora clara en el primer puesto (p = 0,004); entre las 5, con estos vectores, queda a la par (p = 0,69).

Repetido el 28 de diciembre con `gemini-embedding-2`, el modelo de la aplicación, sobre las mismas 238:

| Diseño | 1.ª | Entre las 5 |
|---|---|---|
| Búsqueda sin reranker | 99 | 177 |
| Horizon vota | 113 | 190 |
| **Horizon decide (desplegado)** | **134** | **195** |

Con los vectores de la aplicación, que son los que cuentan, la mejora es clara en las dos columnas (p < 0,001). En el clúster, Horizon
ordena 10 pasajes en 2,6 s de mediana (p95 3,8 s) y ocupa unos 650 MB. Atiende una petición cada vez y deja dos en cola; si
tarda más de 15 s o no responde, ordena Gemini, con 10 s de límite.

La imagen lleva solo ONNX Runtime para CPU con el modelo int8, sin PyTorch ni librerías de GPU: 1 GB.

## ¿Mejora la respuesta final?

**Sí, con claridad, donde cambia lo que el modelo llega a leer.** Horizon mete la sección correcta entre las cinco en 21 preguntas y la saca en 3. En
esas 24, las respuestas correctas pasan de 18 a 24 y no se pierde ninguna (p = 0,03). Las seis que gana fallaban por falta de información (tres decían
que no estaba documentado y a tres les faltaba un dato), y en las tres donde saca la sección la respuesta sigue siendo correcta.

En las otras 48 medidas las respuestas quedan a la par: gana 2 y pierde 3. Además ahorra trabajo: necesitan reintento 3 de las 72 preguntas en vez de 11.
En resumen, arregla respuestas a las que les faltaba la información y conserva 57 de las 60 que ya salían bien.

Medido el 28 de diciembre con 72 de las 238 preguntas, enteras por el bucle correctivo, con Horizon y sin él, sin cambiar nada más. La muestra, los datos
esperados y la prueba estadística se guardaron en git [antes de generar ninguna respuesta](../scripts/eval/rag_answer_sample.json). Corrige lo mismo que en las demás mediciones: código
para los datos y `clef-2`, sin saber la versión, para el respaldo y la pertinencia.

| La sección correcta, al reordenar | En las 238 | Medidas | Bien con Horizon | Bien sin él | Gana / pierde | McNemar |
|---|---|---|---|---|---|---|
| **Entra o sale de las cinco** (la prueba prevista) | 24 | las 24 | **24** | 18 | 6 / 0 | p = 0,03 |
| Está en los dos casos | 174 | 36 al azar | 32 | 34 | 0 / 2 | p = 0,50 |
| No está en ninguno | 40 | 12 al azar | 9 | 8 | 2 / 1 | p = 1 |

- Qué son las tres que pierde: una es casi la misma respuesta con otro veredicto del juez (levantar la demo con el README). Las otras dos sí son
  peores: los spans sin Spring, y qué pasa con el tráfico si falla Weaviate.
- Contando las 238, el efecto neto queda a la par: −0,1 puntos (intervalo del 95 %: −8,9 a +7,1). La mejora se concentra en la décima parte de las preguntas
  en la que cambia la búsqueda, y las dos pérdidas de la muestra de 36 representan a 174. Los veredictos se han dejado como salieron.
- El bucle correctivo es una buena red: sin Horizon, 18 de las 24 ya salían bien aunque solo en 3 estuviera la sección entre las cinco, porque el
  dato suele estar también en otra sección o lo encuentra un reintento.

## Dónde sigue fallando

Quita del primer puesto la sección correcta en 11 de las 238 preguntas y la pone en 46. Las 11 no tienen una causa común que arreglar: son casi empates. En 9 las dos
secciones quedan a menos de 0,75 puntos, cuando el margen habitual de sus aciertos es de 2,2. Se probó a corregirlo, sin mejora:

| Prueba | 1.ª | Entre las 5 |
|---|---|---|
| **Como está: título, sección y texto** | **134** | **195** |
| Sección y texto | 136 | 195 |
| Ruta, sección y texto | 138 | 193 |
| Como está, y los pasajes largos por ventanas | 135 | 194 |
| Ruta, sección y texto, por ventanas | 137 | 193 |

Las diferencias caben en el azar (p ≥ 0,42). Mezclar su puntuación con el orden de la búsqueda (28 combinaciones) tampoco lo supera.

Lo que sí le perjudica de forma clara es **una pregunta que pide dos cosas**: la lee entera y favorece una mitad. De 111 preguntas dobles, las dos secciones llegan al modelo en 30; buscando y
reordenando por separado cada parte que falta, en 81. Es lo que hace ahora el bucle ([medición](evaluation.md#two-questions-in-one)).

## Método

- 236 preguntas sintéticas (generadas con un modelo de NVIDIA, no con Gemini), cada una con una única sección correcta, y
  33 preguntas difíciles escritas a mano.
- Candidatos: la búsqueda híbrida real (`gemini-embedding-2`, alpha 0,65) sobre la documentación indexada, en su mayoría en
  español.
- **Decide**: el orden es el del reranker. **Vota**: se funde con el de la búsqueda por RRF (k=60).
- El pasaje enviado es título + sección + texto, salvo donde pone «solo texto».
- Significación: test de McNemar exacto y pareado frente a la búsqueda.

## Calidad: preguntas sintéticas

En cuántas de las 236 la sección correcta queda 1.ª, entre las 3 o entre las 5 (la aplicación pasa 5 al modelo).

### 10 candidatos (techo: 195)

| Opción | 1.ª | 3 | 5 | MRR |
|---|---|---|---|---|
| Búsqueda sin reranker | 97 | 154 | 176 | 0,549 |
| Cloudflare, solo texto, vota (lo desplegado hasta ahora) | 96 | 157 | 178 | 0,555 |
| Cloudflare, con título, vota | 112 | 166 | 181 | 0,597 |
| mMARCO, decide | 110 | 163 | 182 | 0,594 |
| mMARCO, vota | 116 | 171 | 179 | 0,614 |
| **Horizon, decide (elegido)** | **125** | **174** | **187** | **0,642** |
| Horizon int8, decide | 126 | 174 | 186 | 0,644 |
| Horizon, solo texto, decide | 117 | 168 | 186 | 0,614 |
| Horizon, vota | 108 | 169 | 184 | 0,596 |
| BGE v2 m3, decide | 127 | 168 | 187 | 0,641 |
| Gemini, decide\* | 135 | 177 | 190 | 0,671 |

\* No es una llamada con 10 pasajes: es la de 20 filtrada a los 10 primeros.

### 20 candidatos (techo: 213)

| Opción | 1.ª | 3 | 5 | MRR |
|---|---|---|---|---|
| Búsqueda sin reranker | 97 | 154 | 176 | 0,554 |
| Cloudflare, con título, vota | 114 | 164 | 181 | 0,608 |
| mMARCO, vota | 117 | 172 | 188 | 0,626 |
| Horizon, decide | 127 | 176 | 190 | 0,658 |
| BGE v2 m3, decide | 126 | 166 | 186 | 0,645 |
| BGE v2 m3, vota | 121 | 167 | 191 | 0,634 |
| Gemini, decide | 135 | 186 | 202 | 0,693 |
| Gemini, vota | 113 | 175 | 190 | 0,624 |

### El reranker inglés antiguo

Solo quedaban puntuaciones completas de 17 preguntas con 10 candidatos: la búsqueda acertaba 9 / 13 / 16 (1.ª / 3 / 5) y
él, 6 / 9 / 12 con solo texto y 7 / 12 / 15 con sección y texto: ordenaba estos documentos peor que la búsqueda, y por eso se cambió. Con las
238 preguntas y los vectores anteriores se ve igual: 72 primeras decidiendo él, 99 la misma búsqueda sin reordenar.

## Las 33 preguntas difíciles

La búsqueda sola ya acierta 25 / 31 / 32, así que aquí queda poco que ganar y todas las opciones están a la par. Con 10 candidatos, Horizon da
27 / 28 / 30, BGE v2 m3 27 / 30 / 30, mMARCO 26 / 29 / 30 y Gemini 29 / 30 / 32. La decisión se tomó con las 236, donde sí se distinguen.

## Latencia, tamaño y memoria

Portátil con Core Ultra 5 125U, 8 hilos, un modelo cada vez, p50 / p95. El clúster seguía encendido durante la medición.

| Modelo | 10 pasajes | 20 pasajes | Pesos | Memoria |
|---|---|---|---|---|
| mMARCO PyTorch | 2,1 / 2,4 s | 4,0 / 4,4 s | 471 MB | ~1,4 GB |
| mMARCO ONNX | 1,6 / 1,9 s | 3,3 / 3,8 s | 471 MB | ~2,5 GB |
| mMARCO int8 | 1,4 / 1,7 s | 2,9 / 3,3 s | 119 MB | 2,0 GB |
| Horizon PyTorch | 3,8 / 4,7 s | 7,1 / 7,8 s | 563 MB | ~1,3 GB |
| Horizon ONNX | 3,1 / 3,6 s | 7,0 / 8,1 s | 563 MB | ~1,7 GB |
| Horizon int8 | 3,2 / 4,4 s | 6,4 / 7,0 s | 268 MB | 1,7 GB |
| BGE v2 m3 PyTorch | 20,4 / 22,3 s | 40,0 / 41,7 s | 2,3 GB | 3,3 GB |
| Cloudflare (alojado) | 0,29 / 0,45 s | sin medir | — | — |
| Gemini (alojado) | sin medir | 1,0 / 5,2 s | — | — |

El antiguo, medido dentro del clúster por HTTP (otro arnés, no comparable al detalle): 2,2 s con 10 pasajes y 4,4 s con 20,
con unos 1,9 GB de memoria. Las búsquedas completas de unos 48 s que se le atribuyeron en su día no salen de una sola
llamada; la explicación probable, sin verificar, es que varios reordenados simultáneos competían por la CPU.

Gemini: 5.524 tokens de entrada de mediana (máximo 9.833) y 102 de salida; 23 de 269 ordenaciones omitieron algún pasaje,
que se añade al final en el orden de la búsqueda.

## Límites

- La mejora de la búsqueda se mide en preguntas sintéticas, y cada una admite una sola sección: otro pasaje válido cuenta como fallo.
- Se probaron muchas variantes de la búsqueda y la mejor se eligió sobre los mismos datos: ahí, los p entre 0,01 y 0,05 son orientativos.
- Gemini recibió los candidatos en el orden de la búsqueda, así que su resultado incluye esa pista.
- Los modelos locales truncan a 512 tokens; Horizon se entrenó con 384.
- No se probaron GPU ni la versión «base» de Horizon.

## `gemini-decision-2` como reranker (28/12/2026)

Una llamada por pregunta con los 10 candidatos: una pregunta sí/no por fragmento, P(sí) como puntuación (`scripts/eval/out/rerank-route/dec.py`, modo `batch`).
Desde esta medición ordena en AutoOps; le respaldan `gemini-decision-1` y, detrás, Horizon small (ADR-015). Las cifras de «desplegado» de arriba son las de Horizon.

| Sección correcta | Horizon | `gemini-decision-2` | Gana / pierde | McNemar |
|---|---|---|---|---|
| 1.ª (238 sintéticas) | 134 | 151 | +43 −26 | p = 0,053 |
| Entre las 5 (238) | 195 | 200 | +9 −4 | p = 0,27 |
| 1.ª (33 difíciles) | 28 | 28 | +2 −2 | p = 1 |
| Entre las 5 (33) | 30 | 32 | +2 −0 | p = 0,5 |

El modelo se eligió con las mismas preguntas con las que se compara y ninguna diferencia es concluyente: falta confirmarlo con preguntas nuevas
y medir su efecto en la respuesta final.

`gemini-decision-1`, con los mismos candidatos y la misma petición, como primer respaldo:

| Sección correcta | Horizon | `gemini-decision-1` | `gemini-decision-2` |
|---|---|---|---|
| 1.ª (238 sintéticas) | 134 | 138 | 151 |
| Entre las 5 (238) | 195 | 199 | 200 |
| Entre las 8 (238) | 201 | 202 | 204 |
| 1.ª (33 difíciles) | 28 | 25 | 28 |
| Entre las 5 y entre las 8 (33) | 30 y 31 | 32 y 32 | 32 y 32 |
