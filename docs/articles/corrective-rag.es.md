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
        .addEdge(START, "retrieve")
        .addEdge("retrieve", "topK")
        .addEdge("topK", "grade")
        .addConditionalEdges("grade", edge_async(s -> {
            if (s.ungraded()) return "ok";
            if (s.sufficient() && s.confident()) return "ok";
            if (s.iterations() >= props.maxIterations()) return "ok";
            return "retry";
        }), EdgeMappings.builder().to("expand", "ok").to("rewrite", "retry").build())
        .addEdge("expand", END)
        .addEdge("rewrite", "retrieve")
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
tiene nada del tema, algún trozo sigue quedando primero. Por eso un modelo lee los trozos y dice si contestan. La puntuación solo inclina los casos dudosos: pesa un 30 % en la decisión
de volver a buscar, y nunca basta por sí sola para negar una respuesta ni para ponerle un aviso.

## Evaluar la pregunta del usuario, no tus variantes

«¿Cómo hago rollback de un despliegue y quién lo aprueba?» puede traer cinco trozos excelentes sobre rollback. Todos son
relevantes, y la mitad de la pregunta queda sin responder. El primer calificador de fragmentos era un LLM cuya llamada devolvía dos cosas: un
veredicto por trozo (`SUFFICIENT`, `AMBIGUOUS`, `INSUFFICIENT`) y una cobertura por pregunta (`COVERED`, `PARTIAL`, `NOT_COVERED`).

En qué preguntas van en esa lista me equivoqué. La primera pasada ya generaba variantes de búsqueda, así que las reutilicé
como lista de comprobación. Parecía gratis y fue un error: una variante se escribe para buscar mejor, no para decir lo que
quiere el usuario. Una que se desviaba («políticas de *health check*» para una pregunta sobre *readiness probes*) podía
bajar la confianza de una respuesta correcta o provocar un reintento inútil.

Después el propio calificador separaba la pregunta, en la misma llamada. Iba mejor, pero llegaba tarde: la búsqueda ya se había hecho con las dos mitades en una frase.

## Dos preguntas en una

Una pregunta doble se convierte en un solo vector, a medio camino entre las dos, y el reordenador también la lee
entera: una mitad tapa a la otra. En 111 preguntas dobles, las dos secciones llegaban al modelo en 30.

Las variantes no lo arreglan, porque dicen lo mismo con otras palabras y mantienen las dos mitades en la frase. Lo que funciona es darle a cada parte
su propia búsqueda y su propia reordenación. Primero lo hice en el reintento, con las partes que el calificador echaba en falta. Ahora la pregunta se separa antes de buscar y cada parte recorre el grafo entero:

```java
List<CragState> states = splitter.parts(query).stream().map(part -> invokeGraph(part, partK)).toList();
```

Con los embeddings actuales, las dos secciones se leen sin ningún reintento en 80 de las 111, frente a 45 con una sola búsqueda.

Separar tiene una trampa. El código puede cortar «¿qué es X y cuántos días guarda Y los logs?» por la «y», y con las preguntas de prueba, unidas a propósito, parecía perfecto. La gente escribe
«¿qué es X y quién lo usa?», y el segundo trozo no significa nada solo. La primera versión cortaba por código y un modelo comprobaba los trozos, pero el código no encontraba nada que se le escapara al modelo,
así que lo quité: un modelo de decisión pequeño dice si la pregunta pide varias cosas, y solo entonces un modelo de chat escribe las partes. Si falta cualquiera de los dos, la pregunta se busca entera.

## Un calificador que devuelve una probabilidad

El calificador LLM escribía un JSON con sus veredictos. Un modelo de decisión contesta preguntas cerradas con la probabilidad de cada opción, y no hay salida que interpretar.
Ahora se le pregunta si los trozos contestan a la pregunta, hablan de otra cosa o no tienen que ver. En 283 casos apartados pide 4 reintentos de más
de 205 y se le escapan 4 de los 78 que hacen falta. El modelo grande de la misma familia no lo hace mejor (4 y 3), así que se queda el pequeño. Si falla, califica el LLM como antes.

Dos detalles llevaron más tiempo que el grafo:

- **Un reintento no debe perder lo que ya era bueno.** Hasta la última vuelta el calificador no descarta nada definitivamente,
  así que un trozo mal juzgado una vez tiene una segunda oportunidad.
- **Una respuesta rota del calificador LLM cuenta como insuficiente**, nunca como correcta. Cuesta un reintento y no deshace lo
  que una vuelta anterior ya había juzgado. Lo contrario entregaría al lector pruebas sin revisar como si estuvieran revisadas.
  Si no se puede llegar al modelo, los resultados de la búsqueda vuelven marcados como no evaluados, con confianza baja.

Cada reintento lanza una pregunta reescrita, que se busca en español y en inglés, con una `k` mayor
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
