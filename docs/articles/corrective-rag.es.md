# RAG que se corrige a sí mismo, en Java con LangGraph4j

[English](corrective-rag-java-langgraph4j.md) · Español

Un RAG básico convierte la pregunta en un vector, coge los cinco trozos de documentación más parecidos y pide a un
modelo que responda con ellos. Tiene un fallo que ningún prompt arregla: nunca se pregunta si esos cinco trozos
servían. Siempre vuelve algo, y siempre parece relacionado.

El RAG correctivo (CRAG) añade esa pregunta. Así lo construí en Java para el buscador de documentación interna de
AutoOps, un servidor MCP, con Weaviate, LangChain4j y LangGraph4j. De 77 preguntas ciegas, 70 acaban bien desde la búsqueda
hasta la cita, y dice que no lo sabe en 22 de las 24 que la documentación no cubre. Llegar ahí consistió tanto en quitar como en añadir.

> **Pendiente de volver a medir.** Las cifras del RAG de principio a fin de este artículo son del diseño del 26 de diciembre o
> anterior. Desde entonces han cambiado los prompts, el reordenador, el formato de los embeddings y los reintentos, así que no
> miden el flujo actual.

## Por qué un grafo

El flujo tiene un ciclo: buscar, juzgar y, si las pruebas son flojas, reescribir la pregunta y volver a intentarlo. Una
cadena no puede expresar eso, y un bucle `while` sí, hasta que quieres trazar cada paso o cambiar uno sin tocar los demás.

```java
new StateGraph<>(CragState::new)
        .addNode("retrieve", node_async(new RetrieveNode(retriever, props)))
        .addNode("topK", node_async(new TopKNode()))
        .addNode("grade", node_async(grade))
        .addNode("expand", node_async(new ExpandNode(retriever)))
        .addNode("rewrite", node_async(rewrite))
        .addNode("searchParts", node_async(searchParts))
        .addEdge(START, "retrieve")
        .addEdge("retrieve", "topK")
        .addEdge("topK", "grade")
        .addConditionalEdges("grade", edge_async(s -> {
            if (s.ungraded()) return "ok";
            if (s.sufficient() && !s.lowScore(props.minDecisionScore())) return "ok";
            if (s.iterations() >= props.maxIterations()) return "ok";
            return SearchPartsNode.applies(s) ? "parts" : "retry";
        }), EdgeMappings.builder().to("expand", "ok").to("rewrite", "retry").to("searchParts", "parts").build())
        .addEdge("expand", END)
        .addEdge("rewrite", "retrieve")
        .addEdge("searchParts", "topK")
        .compile();
```

El tope de reintentos está en la arista, en el código. El calificador de fragmentos es un modelo, y un bucle cuya salida depende de la
opinión de un modelo puede no salir nunca.

## Un paso que no se ganó el sitio y otro que tuvo que ganárselo de nuevo

La primera versión hacía lo que recomiendan casi todos los tutoriales: reescribir la pregunta en variantes, buscar con
todas, fusionar las listas con Reciprocal Rank Fusion y reordenar el resultado con un reordenador (un *cross-encoder*).
Luego medí cada paso por separado.

Las variantes añadían llamadas y no encontraban más, así que las quité: la primera pasada busca solo con la pregunta.

Lo del reordenador fue más instructivo. Empecé con el que trae el módulo de Weaviate, `ms-marco-MiniLM-L-6-v2`: venía integrado, corría en CPU y
reordenar es lo que recomienda todo el mundo. Las respuestas eran buenas y nada hacía sospechar. Solo al evaluar cada etapa por separado, y no el
conjunto, apareció el problema: en 33 preguntas difíciles, la búsqueda sola ponía la sección correcta la primera en 23, y con el reordenador en 16. El modelo se
entrenó en inglés y los documentos están en español. El ciclo de reintentos lo tapaba.

Lo apagué, probé uno alojado que apenas aportaba y comparé cinco opciones con los mismos candidatos. Ganó un modelo pequeño y multilingüe, [Horizon
small](https://huggingface.co/Horizon-Labs/multilingual-reranker-small), que ordena como otro mucho mayor en la sexta parte de tiempo. Con 238 preguntas generadas, cada una con una sección correcta:

| Búsqueda | Sección correcta la primera | Entre las cinco primeras |
|---|---|---|
| Solo palabras clave (BM25) | 57 | 106 |
| Solo vectores | 106 | 174 |
| Híbrida, 65 % vectores | 99 | 177 |
| **Híbrida, 10 candidatos reordenados por Horizon small** | **134** | **195** |

La mejora es clara y llega a la respuesta. En las 24 preguntas donde el reordenador cambia si la sección correcta está entre las cinco primeras, las
respuestas correctas pasan de 18 a las 24. Fallaban por falta de información, y ahora la tienen. En el resto quedan a la par, porque el ciclo de
reintentos ya recuperaba muchos de los fallos.

Desde entonces el orden lo decide `gemini-decision-2` y Horizon small queda de respaldo. Lo hizo mejor con las mismas preguntas
con las que se eligió, y falta confirmarlo con otras nuevas. Las cifras del reordenador de este artículo son de Horizon.

Hay una segunda tentación con un reordenador: usar su puntuación como veredicto, porque no cuesta una llamada al modelo.
La puntuación dice qué trozo se parece *más* a la pregunta que los otros, no que la responda. Cuando la documentación no
tiene nada del tema, algún trozo sigue quedando primero. Por eso un modelo evalúa cada trozo. La puntuación sí hace una cosa por sí sola: una mejor nota de `gemini-decision-2` por debajo
de 0,65 pide otra búsqueda aunque el calificador esté conforme, sin quitar lo que este había aceptado.

## Evaluar la pregunta del usuario, no tus variantes

«¿Cómo hago rollback de un despliegue y quién lo aprueba?» puede traer cinco trozos excelentes sobre rollback. Todos son
relevantes, y la mitad de la pregunta queda sin responder. Por eso una llamada al calificador de fragmentos devuelve dos cosas: un
veredicto por trozo (`SUFFICIENT`, `AMBIGUOUS`, `INSUFFICIENT`) y una cobertura por pregunta (`COVERED`, `PARTIAL`, `NOT_COVERED`).

En qué preguntas van en esa lista me equivoqué. La primera pasada ya generaba variantes de búsqueda, así que las reutilicé
como lista de comprobación. Parecía gratis y fue un error: una variante se escribe para buscar mejor, no para decir lo que
quiere el usuario. Una que se desviaba («políticas de *health check*» para una pregunta sobre *readiness probes*) podía
bajar la confianza de una respuesta correcta o provocar un reintento inútil.

Ahora el propio calificador separa la pregunta, en la misma llamada: devuelve cada parte con su cobertura.

## Dos preguntas en una

Saber qué mitad falta sirve para algo más. Una pregunta doble se convierte en un solo vector, a medio camino entre las dos, y el reordenador también la lee
entera: una mitad tapa a la otra. En 111 preguntas dobles, las dos secciones llegaban al modelo en 30.

Las variantes no lo arreglan, porque dicen lo mismo con otras palabras y mantienen las dos mitades en la frase. Lo que funciona es darle a cada parte que falta
su propia búsqueda y su propia reordenación: 81 de 111, con un calificador que no se deje nada. No cuesta ninguna llamada al modelo, porque las partes ya vienen separadas, y cada una aporta de tres a cinco trozos nuevos:

```java
List<List<DocChunk>> found = state.missingParts().stream().limit(MAX_PARTS)
        .map(part -> ranked(part, retriever.candidates(part, pool)))
        .toList();
```

De principio a fin la mejora es sobre todo de trabajo ahorrado: en 31 preguntas, de 3,1 a 2,5 llamadas al modelo, y de 24 a 25 respuestas correctas. La reescritura ya
recuperaba casi todas, solo que más caro. Lo que queda abierto es el calificador de fragmentos, que a veces da por buena media respuesta.

Dos detalles llevaron más tiempo que el grafo:

- **Un reintento no debe perder lo que ya era bueno.** Hasta la última vuelta el calificador no descarta nada definitivamente,
  así que un trozo mal juzgado una vez tiene una segunda oportunidad.
- **Una respuesta rota del calificador cuenta como insuficiente**, nunca como correcta. Cuesta un reintento y no deshace lo
  que una vuelta anterior ya había juzgado. Lo contrario entregaría al lector pruebas sin revisar como si estuvieran revisadas.
  Si no se puede llegar al modelo, los resultados de la búsqueda vuelven marcados como no evaluados, con confianza baja.

Cada reintento lanza una pregunta reescrita, que se busca en español y en inglés, o una búsqueda por cada parte que falta, con una `k` mayor
y más candidatos para el reordenador (10, luego 20 y luego 25). Los trozos ya puntuados no se vuelven a puntuar. Como mucho hay dos reintentos,
lo que acota el peor caso: en este tipo de sistema el coste está en el ciclo.

## Devolver la sección, no el trozo

Los trozos pequeños se encuentran bien y se leen mal. El arreglo habitual guarda cada trozo junto a sus vecinos, y esa fue mi
primera versión. Guardaba cada texto unas tres veces, cruzaba límites de sección y hacía que el calificador juzgara texto que
pertenecía al trozo de al lado.

Ahora un trozo guarda solo su texto y el tamaño de su sección, y cuando las pruebas ya son suficientes decide el nodo `expand`:
una sección de hasta 8.000 caracteres, unos 2.000 *tokens*, vuelve entera, y una mayor, cada acierto con sus vecinos. Antes
había tres tamaños, y la muy grande recibía menos contexto que la mediana, lo que no tenía sentido. La decisión no necesita
ninguna consulta más, porque el tamaño viaja con el trozo.

## Decir cuánto te fías, y que el código diga que no

La cobertura final se convierte en una confianza: `high`, `medium`, `low` o `none`. Viaja con las pruebas hasta el cliente
MCP, y el chat de búsqueda la muestra. Con `none`, el código responde que la documentación no cubre la pregunta y ningún
modelo escribe nada. Un prompt que pide abstenerse funciona hasta que deja de hacerlo. Cuando sí hay con qué escribir, un modelo de decisión pequeño compara la respuesta terminada con
los trozos que leyó el que escribe, y baja la confianza si dice algo que no está en ellos o puede que no conteste a lo preguntado.

La confianza tampoco es perfecta: en las preguntas difíciles, las once sin respuesta se rechazaron, pero dos declaraban
más confianza de la que debían.

## Lo que cuesta y lo que aporta

Con 30 preguntas escritas después de cerrar el diseño y ejecutadas una sola vez:

| | Resultado |
|---|---|
| Correctas de principio a fin | 27 de 30 |
| Datos correctos, cuando los documentos los tienen | 13 de 14 |
| Dice que no lo sabe, cuando no los tienen | 15 de 16 |
| Llamadas al modelo por pregunta | 4,0 |
| Tiempo de respuesta, mediana y percentil 95 | 7,8 s y 12,6 s |

El segundo reintento es buena parte de esa factura. Con uno solo baja de 3,2 a 2,5 llamadas por pregunta en cinco conjuntos
de preguntas, pero deja de encontrarse una respuesta que sí existe, así que me quedé con dos.

Si las respuestas están respaldadas por sus trozos se comprueba en la evaluación, no en la aplicación: un modelo juez lee cada
una junto a sus fragmentos, y el código compara las cifras. El juez necesitó su propio examen. De 42 respuestas con una palabra
cambiada a propósito detectó 22, fallando sobre todo en las negaciones, y con una pregunta más estricta subió a 40. Además, una
persona etiquetó respuestas sin ver ningún veredicto: en las 15 de las que estaba segura, el juez con su primera pregunta y el
código coincidieron con ella en 14. Es una muestra pequeña, y harían falta más etiquetas humanas sobre errores reales.

La lección que me llevo no va de CRAG: cada paso que todo el mundo recomienda cuesta algo en cada pregunta, y solo medir paso a
paso mostró cuáles lo compensaban. Haz la misma comparación con tus documentos antes de copiar los míos.
